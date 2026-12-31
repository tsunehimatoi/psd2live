/*
 * PSD2Live Desktop Host Native Bridge (`psd2live_desktop_host`)
 *
 * Standalone C ABI providing:
 *   1. Skiko window graphics interop probes (macOS Metal, Windows Direct3D 12) and
 *      Windows DXGI tearing swapchain proxy (`TearingSwapChain3`).
 *   2. Zero-copy native GPU editor vector overlay renderer (`P2lDesktopOverlay`)
 *      supporting Direct3D 12, Metal, OpenGL 3.3 Core, and in-place Software RGBA8.
 *
 * All GPU overlay passes use LoadOp = Load on the target color attachment (never clearing
 * existing Artwork pixels) and submit onto the host's shared queue/context with zero CPU readback.
 */

#ifndef PSD2LIVE_DESKTOP_HOST_H
#define PSD2LIVE_DESKTOP_HOST_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Editor vector overlay command opcodes (32-bit word aligned, exact match with p2l-runtime): */
#define PSD2LIVE_OV_CMD_LINE_BATCH     4u
#define PSD2LIVE_OV_CMD_POINT_BATCH    5u
#define PSD2LIVE_OV_CMD_POLYLINE_BATCH 6u
#define PSD2LIVE_OV_CMD_FILL_BATCH     7u

typedef struct P2lDesktopOverlay P2lDesktopOverlay;

/* -------------------------------------------------------------------------
 * 1. Skiko Window Interop
 * ------------------------------------------------------------------------- */

/*
 * Safely probes Skiko's Objective-C `MetalDevice` wrapper (`MetalRedrawer._device` /
 * `MetalContextHandler.device`) and writes its `id<MTLDevice>` and `id<MTLCommandQueue>`.
 * macOS/iOS only; returns false on non-Apple platforms.
 */
bool psd2live_skiko_probe_metal(
    uint64_t metal_device_obj,
    uint64_t *out_mtl_device,
    uint64_t *out_mtl_queue
);

/*
 * Safely probes Skiko's C++ `DirectXDevice` struct (`Direct3DRedrawer.device`) with 4-layer
 * memory, HWND, duplicate-field, and COM `QueryInterface` validation, writing its
 * `ID3D12Device*` and `ID3D12CommandQueue*`.
 * Windows only; returns false on non-Windows platforms.
 */
bool psd2live_skiko_probe_d3d12(
    uint64_t directx_device_ptr,
    uint64_t expected_hwnd,
    uint64_t *out_d3d12_device,
    uint64_t *out_d3d12_queue
);

/*
 * Upgrades Skiko's HWND-backed `IDXGISwapChain3` on `DirectXDevice` in-place to enable
 * `DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING` + `DXGI_SCALING_NONE` via a `TearingSwapChain3` COM proxy.
 * Windows only; returns false on non-Windows platforms.
 */
bool psd2live_skiko_enable_d3d12_tearing(
    uint64_t directx_device_ptr,
    uint64_t expected_hwnd
);

/* -------------------------------------------------------------------------
 * 2. Native GPU Editor Overlay Renderer (`P2lDesktopOverlay`)
 * ------------------------------------------------------------------------- */

P2lDesktopOverlay *psd2live_overlay_create_d3d12(
    uint64_t d3d12_device,
    uint64_t d3d12_command_queue,
    char *error,
    size_t error_capacity
);

P2lDesktopOverlay *psd2live_overlay_create_metal(
    uint64_t mtl_device,
    uint64_t mtl_command_queue,
    char *error,
    size_t error_capacity
);

P2lDesktopOverlay *psd2live_overlay_create_opengl_current(
    char *error,
    size_t error_capacity
);

void psd2live_overlay_destroy(P2lDesktopOverlay *overlay);

/*
 * Records the current D3D12 resource state (`D3D12_RESOURCE_STATES`) of an external
 * `ID3D12Resource*` (`resolve_res` from `p2l_gpu_target_ensure`), mirroring
 * `p2l_gpu_target_notify_state`.
 *
 * - Default when never notified (or notified with 0): `D3D12_RESOURCE_STATE_COMMON` (0).
 * - After Skia's `makeImageSnapshot`: notify `0x800` (`D3D12_RESOURCE_STATE_COPY_SOURCE`).
 * - When a target texture is rebuilt or destroyed, notify `0` to release the tracked entry.
 * - No-op on Metal, OpenGL, or null handles.
 */
void psd2live_overlay_notify_d3d12_state(
    P2lDesktopOverlay *overlay,
    uint64_t native_target_handle,
    uint32_t resource_state
);

/*
 * Draws editor vector overlay commands (`CMD_LINE_BATCH = 4`, `CMD_POINT_BATCH = 5`,
 * `CMD_POLYLINE_BATCH = 6`, `CMD_FILL_BATCH = 7`) directly onto an existing render target
 * with LoadOp = Load (preserving existing Artwork pixels) and zero CPU readback.
 *
 * `native_target_handle` semantics:
 *   - Direct3D 12: `ID3D12Resource*` (`resolve_res` from `p2l_gpu_target_ensure`);
 *                  `native_format` is `DXGI_FORMAT` (e.g. 28 = R8G8B8A8_UNORM, 87 = B8G8R8A8_UNORM).
 *   - Metal:       `id<MTLTexture>` (`resolve_tex` from `p2l_gpu_target_ensure`);
 *                  `native_format` is `MTLPixelFormat` (e.g. 80 = BGRA8Unorm, 70 = RGBA8Unorm).
 *   - OpenGL 3.3:  `GLuint` FBO ID (`p2l_gpu_target_gl_framebuffer`). If the FBO already has a
 *                  stencil attachment (1x single-sampled), draws directly onto it; if it lacks
 *                  stencil (MSAA / 2x SSAA resolve FBO), queries `GL_COLOR_ATTACHMENT0` and binds
 *                  an internal overlay FBO pairing that color attachment with a cached
 *                  `(target_capacity_w, target_capacity_h)` `GL_DEPTH24_STENCIL8` renderbuffer
 *                  without mutating the caller's FBO. All host GL state is saved and restored.
 *
 * Coordinate convention:
 *   `pixel_transform_4` = `{sx, tx, sy, ty}`, mapping canvas `(x, y)` to
 *   `px = (sx * x + tx, sy * y + ty)` in the top-left `(0..logical_w, 0..logical_h)` region of
 *   the `(target_capacity_w, target_capacity_h)` target. If `pixel_transform_4` is NULL,
 *   identity `{1, 0, 1, 0}` is used.
 */
bool psd2live_overlay_draw(
    P2lDesktopOverlay *overlay,
    uint64_t native_target_handle,
    uint32_t target_capacity_w,
    uint32_t target_capacity_h,
    int32_t native_format,
    uint32_t logical_w,
    uint32_t logical_h,
    const float *pixel_transform_4,
    const uint32_t *commands,
    size_t command_words
);

/*
 * Headless in-place software overlay draw onto a top-down premultiplied RGBA8 pixel buffer
 * (`width * height * 4` bytes), preserving existing pixels and matching GPU output pixel-for-pixel.
 */
bool psd2live_overlay_draw_software(
    uint8_t *rgba_premul,
    uint32_t width,
    uint32_t height,
    const float *pixel_transform_4,
    const uint32_t *commands,
    size_t command_words
);

#ifdef __cplusplus
}
#endif

#endif /* PSD2LIVE_DESKTOP_HOST_H */
