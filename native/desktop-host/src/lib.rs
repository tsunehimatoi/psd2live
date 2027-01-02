//! Standalone PSD2Live desktop host native bridge (`psd2live_desktop_host`).
//!
//! Exports:
//! 1. Skiko desktop window graphics interop probes (`psd2live_skiko_probe_metal`,
//!    `psd2live_skiko_probe_d3d12`, `psd2live_skiko_enable_d3d12_tearing`).
//! 2. Zero-copy native GPU editor vector overlay renderer (`P2lDesktopOverlay` across
//!    Direct3D 12, Metal, OpenGL 3.3 Core) and headless in-place Software overlay rasterizer.

mod overlay;
mod overlay_common;
mod software;

#[cfg(target_os = "windows")]
mod d3d12;

#[cfg(any(target_os = "macos", target_os = "ios"))]
mod metal;

#[cfg(not(target_arch = "wasm32"))]
mod opengl;

use std::any::Any;
use std::ffi::c_char;
use std::panic::{self, AssertUnwindSafe};
use std::ptr;

/// Opaque native GPU overlay renderer handle (`P2lDesktopOverlay`).
pub struct P2lDesktopOverlay {
    inner: OverlayBackend,
}

enum OverlayBackend {
    #[cfg(target_os = "windows")]
    D3d12(d3d12::D3d12Overlay),
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    Metal(metal::MetalOverlay),
    #[cfg(not(target_arch = "wasm32"))]
    OpenGl(opengl::OpenGlOverlay),
}

unsafe fn write_error(msg: &str, error: *mut c_char, error_capacity: usize) {
    if error.is_null() || error_capacity == 0 {
        return;
    }
    let bytes = msg.as_bytes();
    let copy_len = bytes.len().min(error_capacity - 1);
    if copy_len > 0 {
        ptr::copy_nonoverlapping(bytes.as_ptr(), error as *mut u8, copy_len);
    }
    *error.add(copy_len) = 0;
}

fn panic_message(payload: &(dyn Any + Send)) -> String {
    if let Some(s) = payload.downcast_ref::<&str>() {
        (*s).to_string()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "Unexpected internal panic".to_string()
    }
}

// ---------------------------------------------------------------------------
// 1. Skiko Window Interop Exports
// ---------------------------------------------------------------------------

#[no_mangle]
pub unsafe extern "C" fn psd2live_skiko_probe_metal(
    metal_device_obj: u64,
    out_mtl_device: *mut u64,
    out_mtl_queue: *mut u64,
) -> bool {
    if out_mtl_device.is_null() || out_mtl_queue.is_null() {
        return false;
    }
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    {
        panic::catch_unwind(AssertUnwindSafe(|| {
            let mut dev = 0u64;
            let mut queue = 0u64;
            let ok = metal::probe_skiko_metal(metal_device_obj, &mut dev, &mut queue);
            if ok {
                *out_mtl_device = dev;
                *out_mtl_queue = queue;
            }
            ok
        }))
        .unwrap_or(false)
    }
    #[cfg(not(any(target_os = "macos", target_os = "ios")))]
    {
        let _ = (metal_device_obj, out_mtl_device, out_mtl_queue);
        false
    }
}

#[no_mangle]
pub unsafe extern "C" fn psd2live_skiko_probe_d3d12(
    directx_device_ptr: u64,
    expected_hwnd: u64,
    out_d3d12_device: *mut u64,
    out_d3d12_queue: *mut u64,
) -> bool {
    if out_d3d12_device.is_null() || out_d3d12_queue.is_null() {
        return false;
    }
    #[cfg(target_os = "windows")]
    {
        panic::catch_unwind(AssertUnwindSafe(|| {
            let mut dev = 0u64;
            let mut queue = 0u64;
            let ok = d3d12::probe_skiko_d3d12(
                directx_device_ptr,
                expected_hwnd,
                &mut dev,
                &mut queue,
            );
            if ok {
                *out_d3d12_device = dev;
                *out_d3d12_queue = queue;
            }
            ok
        }))
        .unwrap_or(false)
    }
    #[cfg(not(target_os = "windows"))]
    {
        let _ = (
            directx_device_ptr,
            expected_hwnd,
            out_d3d12_device,
            out_d3d12_queue,
        );
        false
    }
}

#[no_mangle]
pub unsafe extern "C" fn psd2live_skiko_enable_d3d12_tearing(
    directx_device_ptr: u64,
    expected_hwnd: u64,
) -> bool {
    #[cfg(target_os = "windows")]
    {
        panic::catch_unwind(AssertUnwindSafe(|| {
            d3d12::enable_skiko_d3d12_tearing(directx_device_ptr, expected_hwnd)
        }))
        .unwrap_or(false)
    }
    #[cfg(not(target_os = "windows"))]
    {
        let _ = (directx_device_ptr, expected_hwnd);
        false
    }
}

// ---------------------------------------------------------------------------
// 2. Native GPU Editor Overlay Renderer Exports
// ---------------------------------------------------------------------------

#[no_mangle]
pub unsafe extern "C" fn psd2live_overlay_create_d3d12(
    d3d12_device: u64,
    d3d12_command_queue: u64,
    error: *mut c_char,
    error_capacity: usize,
) -> *mut P2lDesktopOverlay {
    #[cfg(target_os = "windows")]
    {
        match panic::catch_unwind(AssertUnwindSafe(|| {
            d3d12::D3d12Overlay::new(d3d12_device, d3d12_command_queue)
        })) {
            Ok(Ok(ov)) => Box::into_raw(Box::new(P2lDesktopOverlay {
                inner: OverlayBackend::D3d12(ov),
            })),
            Ok(Err(msg)) => {
                write_error(&msg, error, error_capacity);
                ptr::null_mut()
            }
            Err(payload) => {
                write_error(&panic_message(payload.as_ref()), error, error_capacity);
                ptr::null_mut()
            }
        }
    }
    #[cfg(not(target_os = "windows"))]
    {
        let _ = (d3d12_device, d3d12_command_queue);
        write_error(
            "Direct3D 12 overlay renderer is only available on Windows",
            error,
            error_capacity,
        );
        ptr::null_mut()
    }
}

#[no_mangle]
pub unsafe extern "C" fn psd2live_overlay_create_metal(
    mtl_device: u64,
    mtl_command_queue: u64,
    error: *mut c_char,
    error_capacity: usize,
) -> *mut P2lDesktopOverlay {
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    {
        match panic::catch_unwind(AssertUnwindSafe(|| {
            metal::MetalOverlay::new(mtl_device, mtl_command_queue)
        })) {
            Ok(Ok(ov)) => Box::into_raw(Box::new(P2lDesktopOverlay {
                inner: OverlayBackend::Metal(ov),
            })),
            Ok(Err(msg)) => {
                write_error(&msg, error, error_capacity);
                ptr::null_mut()
            }
            Err(payload) => {
                write_error(&panic_message(payload.as_ref()), error, error_capacity);
                ptr::null_mut()
            }
        }
    }
    #[cfg(not(any(target_os = "macos", target_os = "ios")))]
    {
        let _ = (mtl_device, mtl_command_queue);
        write_error(
            "Metal overlay renderer is only available on macOS and iOS",
            error,
            error_capacity,
        );
        ptr::null_mut()
    }
}

#[no_mangle]
pub unsafe extern "C" fn psd2live_overlay_create_opengl_current(
    error: *mut c_char,
    error_capacity: usize,
) -> *mut P2lDesktopOverlay {
    #[cfg(not(target_arch = "wasm32"))]
    {
        match panic::catch_unwind(AssertUnwindSafe(opengl::OpenGlOverlay::new_current)) {
            Ok(Ok(ov)) => Box::into_raw(Box::new(P2lDesktopOverlay {
                inner: OverlayBackend::OpenGl(ov),
            })),
            Ok(Err(msg)) => {
                write_error(&msg, error, error_capacity);
                ptr::null_mut()
            }
            Err(payload) => {
                write_error(&panic_message(payload.as_ref()), error, error_capacity);
                ptr::null_mut()
            }
        }
    }
    #[cfg(target_arch = "wasm32")]
    {
        write_error(
            "OpenGL overlay renderer is not available on wasm32",
            error,
            error_capacity,
        );
        ptr::null_mut()
    }
}

#[no_mangle]
pub unsafe extern "C" fn psd2live_overlay_destroy(overlay: *mut P2lDesktopOverlay) {
    if !overlay.is_null() {
        let _ = panic::catch_unwind(AssertUnwindSafe(|| {
            drop(Box::from_raw(overlay));
        }));
    }
}

#[no_mangle]
pub unsafe extern "C" fn psd2live_overlay_notify_d3d12_state(
    overlay: *mut P2lDesktopOverlay,
    native_target_handle: u64,
    resource_state: u32,
) {
    if overlay.is_null() || native_target_handle == 0 {
        return;
    }
    #[cfg(target_os = "windows")]
    {
        let _ = panic::catch_unwind(AssertUnwindSafe(|| {
            if let OverlayBackend::D3d12(ref mut d3d) = (*overlay).inner {
                d3d.notify_target_state(native_target_handle, resource_state);
            }
        }));
    }
    #[cfg(not(target_os = "windows"))]
    {
        let _ = (overlay, native_target_handle, resource_state);
    }
}

#[no_mangle]
pub unsafe extern "C" fn psd2live_overlay_draw(
    overlay: *mut P2lDesktopOverlay,
    native_target_handle: u64,
    target_capacity_w: u32,
    target_capacity_h: u32,
    native_format: i32,
    logical_w: u32,
    logical_h: u32,
    pixel_transform_4: *const f32,
    commands: *const u32,
    command_words: usize,
) -> bool {
    if overlay.is_null()
        || native_target_handle == 0
        || target_capacity_w == 0
        || target_capacity_h == 0
        || logical_w == 0
        || logical_h == 0
        || logical_w > target_capacity_w
        || logical_h > target_capacity_h
    {
        return false;
    }
    if command_words == 0 {
        return true;
    }
    if commands.is_null() {
        return false;
    }
    panic::catch_unwind(AssertUnwindSafe(|| {
        let tr = if pixel_transform_4.is_null() {
            [1.0, 0.0, 1.0, 0.0]
        } else {
            [
                *pixel_transform_4,
                *pixel_transform_4.add(1),
                *pixel_transform_4.add(2),
                *pixel_transform_4.add(3),
            ]
        };
        let words = std::slice::from_raw_parts(commands, command_words);
        match &mut (*overlay).inner {
            #[cfg(target_os = "windows")]
            OverlayBackend::D3d12(d3d) => d3d.draw(
                native_target_handle,
                target_capacity_w,
                target_capacity_h,
                native_format,
                logical_w,
                logical_h,
                tr,
                words,
            ),
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            OverlayBackend::Metal(mtl) => mtl.draw(
                native_target_handle,
                target_capacity_w,
                target_capacity_h,
                native_format,
                logical_w,
                logical_h,
                tr,
                words,
            ),
            #[cfg(not(target_arch = "wasm32"))]
            OverlayBackend::OpenGl(ogl) => ogl.draw(
                native_target_handle,
                target_capacity_w,
                target_capacity_h,
                native_format,
                logical_w,
                logical_h,
                tr,
                words,
            ),
        }
    }))
    .unwrap_or(false)
}

#[no_mangle]
pub unsafe extern "C" fn psd2live_overlay_draw_software(
    rgba_premul: *mut u8,
    width: u32,
    height: u32,
    pixel_transform_4: *const f32,
    commands: *const u32,
    command_words: usize,
) -> bool {
    if rgba_premul.is_null() || width == 0 || height == 0 {
        return false;
    }
    if command_words == 0 {
        return true;
    }
    if commands.is_null() {
        return false;
    }
    panic::catch_unwind(AssertUnwindSafe(|| {
        let Some(byte_len) = (width as usize)
            .checked_mul(height as usize)
            .and_then(|p| p.checked_mul(4))
        else {
            return false;
        };
        let buf = std::slice::from_raw_parts_mut(rgba_premul, byte_len);
        let tr = if pixel_transform_4.is_null() {
            [1.0, 0.0, 1.0, 0.0]
        } else {
            [
                *pixel_transform_4,
                *pixel_transform_4.add(1),
                *pixel_transform_4.add(2),
                *pixel_transform_4.add(3),
            ]
        };
        let words = std::slice::from_raw_parts(commands, command_words);
        software::draw_overlay_software(buf, width, height, tr, words)
    }))
    .unwrap_or(false)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::overlay::{CMD_FILL_BATCH, CMD_LINE_BATCH, CMD_POINT_BATCH, CMD_POLYLINE_BATCH};

    #[test]
    fn c_abi_software_overlay_renders_lines_points_polylines_even_odd_fills_and_bounds() {
        let w = 64u32;
        let h = 64u32;
        // Pre-fill with non-zero Artwork background (40, 80, 120, 255) to verify LoadOp = Load!
        let mut pixels = vec![0u8; (w * h * 4) as usize];
        for p in pixels.chunks_exact_mut(4) {
            p.copy_from_slice(&[40, 80, 120, 255]);
        }

        let mut cmds = Vec::new();
        // 1. LineBatch: white horizontal line y=8, x=4..60, width=2
        cmds.extend_from_slice(&[CMD_LINE_BATCH, 0xFFFF_FFFF, 2.0f32.to_bits(), 1]);
        for &v in &[4.0f32, 8.0, 60.0, 8.0] {
            cmds.push(v.to_bits());
        }
        // 2. PointBatch: green fill, yellow ring at (48, 20), radius=6, ring=2
        cmds.extend_from_slice(&[
            CMD_POINT_BATCH,
            0xFF00_FF00,
            0xFFFF_FF00,
            6.0f32.to_bits(),
            2.0f32.to_bits(),
            1,
        ]);
        for &v in &[48.0f32, 20.0] {
            cmds.push(v.to_bits());
        }
        // 3. PolylineBatch: semi-transparent red closed square (once_stencil prevents corner doubling)
        cmds.extend_from_slice(&[CMD_POLYLINE_BATCH, 0x80FF_0000, 4.0f32.to_bits(), 1, 4]);
        for &v in &[8.0f32, 18.0, 28.0, 18.0, 28.0, 38.0, 8.0, 38.0] {
            cmds.push(v.to_bits());
        }
        // 4. FillBatch: even-odd donut (outer [8..44, 42..60], inner hole [18..34, 46..56])
        cmds.extend_from_slice(&[CMD_FILL_BATCH, 0xFF00_80FF, 2, 4]);
        for &v in &[8.0f32, 42.0, 44.0, 42.0, 44.0, 60.0, 8.0, 60.0] {
            cmds.push(v.to_bits());
        }
        cmds.push(4);
        for &v in &[18.0f32, 46.0, 34.0, 46.0, 34.0, 56.0, 18.0, 56.0] {
            cmds.push(v.to_bits());
        }
        // 5. Out-of-bounds line (must clip safely without panicking)
        cmds.extend_from_slice(&[CMD_LINE_BATCH, 0xFFFF_00FF, 3.0f32.to_bits(), 1]);
        for &v in &[-50.0f32, -50.0, 200.0, -50.0] {
            cmds.push(v.to_bits());
        }

        let tr = [1.0f32, 0.0, 1.0, 0.0];
        let ok = unsafe {
            psd2live_overlay_draw_software(
                pixels.as_mut_ptr(),
                w,
                h,
                tr.as_ptr(),
                cmds.as_ptr(),
                cmds.len(),
            )
        };
        assert!(ok);

        let px = |x: u32, y: u32| -> [u8; 4] {
            let off = ((y * w + x) * 4) as usize;
            [pixels[off], pixels[off + 1], pixels[off + 2], pixels[off + 3]]
        };

        // Untouched corner preserves background
        assert_eq!(px(0, 0), [40, 80, 120, 255]);
        // Line interior is pure white
        assert_eq!(px(30, 8), [255, 255, 255, 255]);
        // Point center is green fill; ring at (53, 20) (dist=5.5, radius=6, ring=2) is yellow
        assert_eq!(px(48, 20), [0, 255, 0, 255]);
        assert!(px(53, 20)[0] > 200 && px(53, 20)[1] > 200 && px(53, 20)[2] < 20);
        // Polyline once_stencil: corner (8, 18) must match straight edge (18, 18) without alpha doubling!
        let corner = px(8, 18);
        let edge = px(18, 18);
        for c in 0..4 {
            assert!(
                (corner[c] as i32 - edge[c] as i32).abs() <= 1,
                "once_stencil mismatch: corner={corner:?} edge={edge:?}"
            );
        }
        assert!(edge[0] > 140 && edge[0] < 160, "expected ~50% blended red over 40, got {edge:?}");
        // Even-odd fill: ring pixel (12, 50) is filled blue (0, 128, 255, 255); hole (26, 51) preserves background!
        assert_eq!(px(12, 50), [0, 128, 255, 255]);
        assert_eq!(px(26, 51), [40, 80, 120, 255]);
    }

    #[test]
    fn c_abi_software_overlay_handles_y_flip_transform_and_validation() {
        let w = 32u32;
        let h = 32u32;
        let mut pixels = vec![0u8; (w * h * 4) as usize];
        // Negative sy transform (like PSD2Live viewport: sx=2, tx=16, sy=-2, ty=16)
        // Canvas point (0, 5) -> screen (16, 6).
        let tr = [2.0f32, 16.0, -2.0, 16.0];
        let cmds = [
            CMD_POINT_BATCH,
            0xFFFF_0000,
            0xFFFF_0000,
            2.0f32.to_bits(),
            0.0f32.to_bits(),
            1,
            0.0f32.to_bits(),
            5.0f32.to_bits(),
        ];
        assert!(unsafe {
            psd2live_overlay_draw_software(
                pixels.as_mut_ptr(),
                w,
                h,
                tr.as_ptr(),
                cmds.as_ptr(),
                cmds.len(),
            )
        });
        let off = ((6 * w + 16) * 4) as usize;
        assert_eq!(&pixels[off..off + 4], &[255, 0, 0, 255]);

        // Unknown opcode rejected cleanly
        let bad = [99u32];
        assert!(!unsafe {
            psd2live_overlay_draw_software(pixels.as_mut_ptr(), w, h, tr.as_ptr(), bad.as_ptr(), 1)
        });
        // Truncated command rejected cleanly
        let trunc = [CMD_LINE_BATCH, 0xFFFF_FFFF, 2.0f32.to_bits(), 2, 0, 0];
        assert!(!unsafe {
            psd2live_overlay_draw_software(
                pixels.as_mut_ptr(),
                w,
                h,
                tr.as_ptr(),
                trunc.as_ptr(),
                trunc.len(),
            )
        });
        // Empty command stream is a valid no-op
        assert!(unsafe {
            psd2live_overlay_draw_software(pixels.as_mut_ptr(), w, h, ptr::null(), ptr::null(), 0)
        });
    }

    #[test]
    fn c_abi_null_and_cross_platform_guards() {
        unsafe {
            let mut dev = 0u64;
            let mut queue = 0u64;
            assert!(!psd2live_skiko_probe_metal(0, &mut dev, &mut queue));
            assert!(!psd2live_skiko_probe_metal(0, ptr::null_mut(), &mut queue));
            assert!(!psd2live_skiko_probe_d3d12(0, 0, &mut dev, &mut queue));
            assert!(!psd2live_skiko_probe_d3d12(0, 0, &mut dev, ptr::null_mut()));
            assert!(!psd2live_skiko_enable_d3d12_tearing(0, 0));

            let mut err = [0 as c_char; 128];
            assert!(psd2live_overlay_create_d3d12(0, 0, err.as_mut_ptr(), err.len()).is_null());
            assert!(psd2live_overlay_create_metal(0, 0, err.as_mut_ptr(), err.len()).is_null());
            psd2live_overlay_destroy(ptr::null_mut());
            assert!(!psd2live_overlay_draw(
                ptr::null_mut(),
                1,
                64,
                64,
                28,
                64,
                64,
                ptr::null(),
                ptr::null(),
                0
            ));
        }
    }
}
