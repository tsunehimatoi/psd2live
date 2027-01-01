//! Multi-GPU & multi-backend hardware + CPU conformance suite for `p2l-runtime`.
//!
//! Enumerates and validates EVERY available physical GPU, software rasterizer (WARP / Lavapipe /
//! llvmpipe), and CPU reference across all supported graphics APIs on the current platform:
//! - CPU reference (`p2l_render`) & Software GPU (`p2l_gpu_create_software`)
//! - Vulkan 1.1+ (`p2l_gpu_create_vulkan`): every graphics-capable `VkPhysicalDevice` individually
//!   (e.g. discrete NVIDIA + integrated Intel on dual-GPU laptops, RTX + Mesa Lavapipe on Linux),
//!   plus standalone init and rapid create/destroy + error-path lifecycle checks.
//! - Direct3D 12 (Windows, `p2l_gpu_create_d3d12`): every DXGI hardware adapter + WARP.
//! - Direct3D 11 (Windows, `p2l_gpu_create_d3d11`): every DXGI hardware adapter + WARP.
//! - OpenGL (Windows WGL 3.3 Core; Linux headless EGL Surfaceless Desktop GL 3.3+ Core + GLES 3.0+
//!   + GLX when `DISPLAY` is set).
//! - Metal (macOS, `p2l_gpu_create_metal`): every `MTLDevice` returned by `MTLCopyAllDevices()`.
//!
//! Environment enforcement variables (all optional; prevent silent skips on CI or GPU test rigs):
//! - `P2L_MIN_VULKAN_HW_GPUS=N`: require at least `N` non-CPU Vulkan GPUs to pass.
//! - `P2L_REQUIRE_VULKAN=1`: fail if no Vulkan device (hardware or Lavapipe) passes.
//! - `P2L_MIN_D3D12_HW_ADAPTERS=N`: require at least `N` hardware D3D12 adapters (+ WARP) to pass.
//! - `P2L_MIN_D3D11_HW_ADAPTERS=N`: require at least `N` hardware D3D11 adapters (+ WARP) to pass.
//! - `P2L_REQUIRE_OPENGL=1`: fail if no OpenGL context passes.
//! - `P2L_REQUIRE_METAL=1`: fail if no Metal device passes.

#![cfg(feature = "gpu-software")]
#![allow(non_snake_case, non_camel_case_types, dead_code)]

use std::ffi::CStr;
#[cfg(any(
    all(not(target_arch = "wasm32"), any(feature = "gpu-vulkan", feature = "gpu-opengl")),
    all(target_os = "windows", any(feature = "gpu-d3d12", feature = "gpu-d3d11")),
    all(target_os = "macos", feature = "gpu-metal")
))]
use std::ffi::{c_char, c_void};
use std::ptr;
use std::sync::{Arc, OnceLock};

use p2l_runtime::ffi::{
    p2l_evaluate, p2l_gpu_adapter_name, p2l_gpu_backend, p2l_gpu_create_software, p2l_gpu_destroy,
    p2l_gpu_draw_rig, p2l_gpu_draw_rig_transform, p2l_gpu_free_texture, p2l_gpu_target_create,
    p2l_gpu_target_destroy, p2l_gpu_target_ensure, p2l_gpu_target_notify_state,
    p2l_gpu_target_read_pixels, p2l_gpu_update_texture, p2l_gpu_upload_texture, p2l_physics_reset,
    p2l_render, p2l_render_texture, p2l_set_parameter, p2l_surface_bind_texture,
    p2l_surface_uv_to_screen, p2l_update, Handle, Model,
};
use p2l_runtime::ffi::{p2l_gpu_draw_canvas_scene, p2l_gpu_free_mesh, p2l_gpu_sync_mesh};
#[cfg(all(not(target_arch = "wasm32"), feature = "gpu-opengl"))]
use p2l_runtime::ffi::p2l_gpu_create_opengl_current;
#[cfg(all(not(target_arch = "wasm32"), feature = "gpu-vulkan"))]
use p2l_runtime::ffi::{p2l_gpu_create_vulkan, VulkanInit};
#[cfg(all(target_os = "windows", feature = "gpu-d3d11"))]
use p2l_runtime::ffi::p2l_gpu_create_d3d11;
#[cfg(all(target_os = "windows", feature = "gpu-d3d12"))]
use p2l_runtime::ffi::p2l_gpu_create_d3d12;
#[cfg(all(target_os = "macos", feature = "gpu-metal"))]
use p2l_runtime::ffi::p2l_gpu_create_metal;

#[cfg(all(target_os = "macos", feature = "gpu-metal"))]
use p2l_runtime::gpu::BACKEND_METAL;
#[cfg(all(target_os = "windows", feature = "gpu-d3d11"))]
use p2l_runtime::gpu::BACKEND_D3D11;
#[cfg(all(target_os = "windows", feature = "gpu-d3d12"))]
use p2l_runtime::gpu::BACKEND_D3D12;
#[cfg(all(not(target_arch = "wasm32"), feature = "gpu-opengl"))]
use p2l_runtime::gpu::BACKEND_OPENGL;
#[cfg(all(not(target_arch = "wasm32"), feature = "gpu-vulkan"))]
use p2l_runtime::gpu::BACKEND_VULKAN;
use p2l_runtime::gpu::{
    GpuDevice, GpuRenderTarget, BACKEND_SOFTWARE, FILTER_BILINEAR, FILTER_TRILINEAR,
    PIXEL_RGBA8_STRAIGHT,
};
use p2l_runtime::gpu::{
    CMD_BEGIN_GROUP, CMD_DRAW_LEAF, CMD_END_GROUP, CMD_TEXTURE_QUAD, FILTER_NEAREST,
    GROUP_FLAG_INVERT_MASK, LEAF_FLAG_HAS_TINT, LEAF_FLAG_INVERT_MASK, PIXEL_RGBA8_PREMUL,
    QUAD_FLAG_NEAREST_MAG,
};
use p2l_runtime::rig::*;
use p2l_runtime::surface::DynamicSurface;

const CANVAS_W: u32 = 240;
const CANVAS_H: u32 = 160;

// =============================================================================
// Driver serialization guard (avoids NVIDIA WGL/EGL/Vulkan driver races)
// =============================================================================

#[cfg(any(
    all(not(target_arch = "wasm32"), any(feature = "gpu-vulkan", feature = "gpu-opengl")),
    all(target_os = "macos", feature = "gpu-metal")
))]
mod driver_turn {
    use std::sync::{Mutex, MutexGuard, PoisonError};
    #[cfg(target_os = "windows")]
    use std::{
        ffi::c_void,
        os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle},
    };

    #[cfg(target_os = "windows")]
    #[link(name = "kernel32", kind = "dylib")]
    extern "system" {
        fn GetCurrentThreadId() -> u32;
        fn OpenThread(dwDesiredAccess: u32, bInheritHandle: i32, dwThreadId: u32) -> *mut c_void;
        fn WaitForSingleObject(hHandle: *mut c_void, dwMilliseconds: u32) -> u32;
    }

    #[cfg(target_os = "windows")]
    static LAST_THREAD: Mutex<Option<(u32, OwnedHandle)>> = Mutex::new(None);
    #[cfg(not(target_os = "windows"))]
    static DRIVER_LOCK: Mutex<()> = Mutex::new(());

    pub struct DriverTurn {
        #[cfg(target_os = "windows")]
        _guard: MutexGuard<'static, Option<(u32, OwnedHandle)>>,
        #[cfg(not(target_os = "windows"))]
        _guard: MutexGuard<'static, ()>,
    }

    impl DriverTurn {
        #[cfg(target_os = "windows")]
        pub fn take() -> Self {
            const SYNCHRONIZE: u32 = 0x0010_0000;
            const INFINITE: u32 = u32::MAX;
            const WAIT_OBJECT_0: u32 = 0;

            let mut guard = LAST_THREAD.lock().unwrap_or_else(PoisonError::into_inner);
            unsafe {
                let id = GetCurrentThreadId();
                if let Some((last_id, handle)) = guard.take() {
                    if last_id != id {
                        let waited = WaitForSingleObject(handle.as_raw_handle(), INFINITE);
                        assert_eq!(waited, WAIT_OBJECT_0, "waiting for previous GPU test thread");
                    }
                }
                let handle = OpenThread(SYNCHRONIZE, 0, id);
                assert!(!handle.is_null(), "OpenThread failed");
                *guard = Some((id, OwnedHandle::from_raw_handle(handle)));
            }
            Self { _guard: guard }
        }

        #[cfg(not(target_os = "windows"))]
        pub fn take() -> Self {
            Self {
                _guard: DRIVER_LOCK.lock().unwrap_or_else(PoisonError::into_inner),
            }
        }
    }
}

fn env_min(name: &str) -> usize {
    std::env::var(name)
        .ok()
        .and_then(|v| v.parse::<usize>().ok())
        .unwrap_or(0)
}

fn env_flag(name: &str) -> bool {
    matches!(
        std::env::var(name).ok().as_deref(),
        Some("1") | Some("true") | Some("TRUE") | Some("yes")
    )
}

// =============================================================================
// Shared Multi-Feature Showcase Rig + CPU & Software GPU Reference Oracle
// =============================================================================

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

fn quad_geom(
    x: f32,
    y: f32,
    w: f32,
    h: f32,
    u0: f32,
    v0: f32,
    u1: f32,
    v1: f32,
    back_facing: bool,
) -> Geometry {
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

struct ShowcaseFixture {
    rig: Rig,
    pages: Vec<(u32, u32, Vec<u8>)>,
    glow_pixel: (u32, u32),
    flip_pixel: (u32, u32),
}

fn build_showcase_fixture() -> ShowcaseFixture {
    let parameters = vec![
        Parameter { id: "ParamAnim".into(), name: "Anim".into(), min: 0.0, max: 1.0, default: 0.0, blend: false, repeat: false },
        Parameter { id: "ParamBlend".into(), name: "Blend".into(), min: 0.0, max: 1.0, default: 0.0, blend: true, repeat: false },
        Parameter { id: "ParamLimit".into(), name: "Limit".into(), min: 0.0, max: 1.0, default: 1.0, blend: false, repeat: false },
        Parameter { id: "ParamPhysOut".into(), name: "PhysOut".into(), min: -30.0, max: 30.0, default: 0.0, blend: false, repeat: false },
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

    let deformers = vec![Deformer {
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
    }];

    let bones = vec![Bone {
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
                    (vec![1], Pivot { x: 153.0, y: 122.0, angle: 16.0, scale: 1.04 }),
                ],
            )
            .unwrap(),
        ),
        shapes: vec![],
    }];

    let mut meshes = Vec::new();
    let mut parts = Vec::new();
    let mut root_children = Vec::new();

    // Zone 1: All 18 ColorBlend x 5 AlphaBlend modes (90 combinations)
    for b in 0..18u8 {
        for a in 0..5u8 {
            let x = 2.0 + (b as f32) * 12.0;
            let y = 2.0 + (a as f32) * 9.0;
            let bg_idx = meshes.len();
            meshes.push(base_mesh(
                &format!("bg_{b}_{a}"),
                quad_geom(x, y, 10.0, 7.0, 0.1, 0.4, 0.5, 0.9, false),
                0,
                100.0,
            ));
            root_children.push(RenderNode::Mesh(bg_idx));

            let top_idx = meshes.len();
            let mut top = base_mesh(
                &format!("top_{b}_{a}"),
                quad_geom(x + 1.0, y + 1.0, 8.0, 5.0, 0.5, 0.1, 0.95, 0.65, false),
                0,
                110.0,
            );
            top.blend = b;
            top.alpha_blend = a;
            meshes.push(top);
            root_children.push(RenderNode::Mesh(top_idx));
        }
    }

    // Zone 2: Premultiplied additive glow over alpha=0 transparent canvas
    let glow_idx = meshes.len();
    let mut glow = base_mesh("glow_add", quad_geom(8.0, 54.0, 24.0, 24.0, 0.0, 0.0, 1.0, 1.0, false), 4, 200.0);
    glow.blend = 1; // AddPremultiplied
    glow.opacity = 0.85;
    meshes.push(glow);
    root_children.push(RenderNode::Mesh(glow_idx));

    // Zone 3: Shared normal + inverted + culled back-facing masks
    let mask_idx = meshes.len();
    let mut mask = base_mesh("mask_main", quad_geom(46.0, 54.0, 32.0, 28.0, 0.2, 0.2, 0.9, 0.9, false), 0, 210.0);
    mask.visible = false;
    meshes.push(mask);

    let mask_cull_idx = meshes.len();
    let mut mask_cull = base_mesh("mask_cull", quad_geom(42.0, 52.0, 40.0, 32.0, 0.2, 0.2, 0.9, 0.9, true), 1, 210.0);
    mask_cull.visible = false;
    mask_cull.culling = true;
    meshes.push(mask_cull);

    let masked_norm = meshes.len();
    let mut mn = base_mesh("masked_norm", quad_geom(40.0, 52.0, 42.0, 30.0, 0.0, 0.0, 1.0, 1.0, false), 1, 220.0);
    mn.masked_by = vec![mask_idx, mask_cull_idx];
    meshes.push(mn);
    root_children.push(RenderNode::Mesh(masked_norm));

    let masked_inv = meshes.len();
    let mut mi = base_mesh("masked_inv", quad_geom(40.0, 52.0, 42.0, 30.0, 0.0, 0.0, 1.0, 1.0, false), 2, 225.0);
    mi.masked_by = vec![mask_idx];
    mi.invert_mask = true;
    mi.opacity = 0.7;
    meshes.push(mi);
    root_children.push(RenderNode::Mesh(masked_inv));

    // Zone 4: Nested Isolated offscreen groups with multiply/screen colors & bone influence
    let iso_outer_mesh = meshes.len();
    let mut om = base_mesh("iso_outer_m", quad_geom(10.0, 96.0, 48.0, 48.0, 0.0, 0.0, 1.0, 1.0, false), 3, 300.0);
    om.parent = Some(0);
    meshes.push(om);

    let iso_inner_mesh = meshes.len();
    let mut im = base_mesh("iso_inner_m", quad_geom(20.0, 106.0, 28.0, 28.0, 0.0, 0.0, 1.0, 1.0, false), 4, 305.0);
    im.blend = 1;
    meshes.push(im);

    let comp_inner = Composite {
        blend: 10, // Screen
        alpha_blend: 0,
        masked_by: vec![],
        masked_by_parts: vec![],
        invert_mask: false,
        opacity: 0.85,
        multiply: [0.95, 0.9, 1.0],
        screen: [0.05, 0.02, 0.0],
    };
    let p_inner = parts.len();
    parts.push(Part {
        id: "IsoInner".into(),
        name: "IsoInner".into(),
        visible: true,
        sketch: false,
        group_mode: 2,
        draw_order: 308,
        children: vec![Child::Mesh(iso_inner_mesh)],
        channels: vec![],
        composite: comp_inner.clone(),
        shapes: vec![],
    });
    let comp_outer = Composite {
        blend: 6, // Multiply
        alpha_blend: 0,
        masked_by: vec![],
        masked_by_parts: vec![],
        invert_mask: false,
        opacity: 0.9,
        multiply: [0.92, 0.96, 0.88],
        screen: [0.02, 0.03, 0.04],
    };
    let p_outer = parts.len();
    parts.push(Part {
        id: "IsoOuter".into(),
        name: "IsoOuter".into(),
        visible: true,
        sketch: false,
        group_mode: 2,
        draw_order: 310,
        children: vec![Child::Mesh(iso_outer_mesh), Child::Part(p_inner)],
        channels: vec![],
        composite: comp_outer.clone(),
        shapes: vec![],
    });
    root_children.push(RenderNode::Group(RenderGroup {
        part: Some(p_outer),
        draw_order: 310,
        channels: vec![],
        composite: Some(comp_outer),
        children: vec![
            RenderNode::Mesh(iso_outer_mesh),
            RenderNode::Group(RenderGroup {
                part: Some(p_inner),
                draw_order: 308,
                channels: vec![],
                composite: Some(comp_inner),
                children: vec![RenderNode::Mesh(iso_inner_mesh)],
            }),
        ],
    }));

    // Zone 5: DrawOrder flip via BlendShape + Limit + Bone SKIN_DQS mesh
    let flip_red = meshes.len();
    meshes.push(base_mesh("flip_red", quad_geom(180.0, 54.0, 36.0, 36.0, 0.0, 0.0, 1.0, 1.0, false), 1, 400.0));
    root_children.push(RenderNode::Mesh(flip_red));

    let flip_blue = meshes.len();
    let mut fb = base_mesh("flip_blue", quad_geom(180.0, 54.0, 36.0, 36.0, 0.0, 0.0, 1.0, 1.0, false), 2, 390.0);
    fb.shapes = vec![Binding {
        parameter: 1,
        keys: vec![0.0, 1.0],
        neutral: 0,
        shapes: vec![
            None,
            Some(MeshShape {
                deltas: vec![0.0; 8],
                draw_order: 480.0,
                opacity: 1.0,
                multiply: [1.0; 3],
                screen: [0.0; 3],
            }),
        ],
        limits: vec![Limit { parameter: 2, points: vec![(0.0, 0.0), (1.0, 1.0)] }],
    }];
    meshes.push(fb);
    root_children.push(RenderNode::Mesh(flip_blue));

    let bone_mesh = meshes.len();
    let mut bm = base_mesh("bone_dqs", quad_geom(132.0, 108.0, 36.0, 32.0, 0.0, 0.0, 1.0, 1.0, false), 0, 420.0);
    bm.influences = vec![DeformInfluence {
        source: InfluenceSource::Bone(0),
        weights: vec![1.0; 4],
        blend_mode: InfluenceBlendMode::SkinDqs,
        vertex_indices: vec![],
        intensity: 1.0,
        intensity_channels: vec![],
        intensity_modulators: vec![],
        source_rest_positions: None,
        local_offsets: None,
        local_shapes: vec![],
    }];
    meshes.push(bm);
    root_children.push(RenderNode::Mesh(bone_mesh));

    // Simple physics group
    let norm = Normalization {
        position_min: -10.0,
        position_default: 0.0,
        position_max: 10.0,
        angle_min: -10.0,
        angle_default: 0.0,
        angle_max: 10.0,
    };
    let physics = vec![PhysicsGroup {
        id: "PhysMain".into(),
        name: "PhysMain".into(),
        inputs: vec![PhysicsInput { parameter: 0, weight: 100.0, source: PhysicsSource::Angle, reflect: false }],
        outputs: vec![PhysicsOutput { parameter: 3, vertex: 1, scale: 3.0, weight: 100.0, source: PhysicsSource::Angle, reflect: false }],
        segments: vec![PhysicsSegment { length: 10.0, mobility: 0.9, delay: 0.9, acceleration: 1.2 }],
        normalization: norm,
    }];

    let transform_order = Rig::compute_transform_order(&deformers, &bones).unwrap();
    let rig = Rig {
        canvas: Canvas {
            width: CANVAS_W as f32,
            height: CANVAS_H as f32,
            origin_x: 0.0,
            origin_y: 0.0,
            pixels_per_unit: Some(120.0),
        },
        parameters,
        deformers,
        bones,
        parts,
        meshes,
        surface_slices: vec![],
        glues: vec![],
        render: RenderGroup {
            part: None,
            draw_order: 500,
            channels: vec![],
            composite: None,
            children: root_children,
        },
        textures,
        physics_fps: 60.0,
        physics_gravity: [0.0, -1.0],
        physics_wind: [0.0, 0.0],
        physics,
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

    ShowcaseFixture {
        rig,
        pages,
        glow_pixel: (20, 66),
        flip_pixel: (198, 72),
    }
}

/// Runs the full rig conformance suite (all 90 blend modes, masks, nested isolated groups,
/// additive glow over alpha=0, drawOrder flip, bone skinning, 1x / 4x MSAA / 2x SSAA, multiple
/// poses & viewports) plus turned views, a bound surface texture and canvas-scene stress tests on `gpu`
/// and compares pixel-by-pixel against CPU `p2l_render` and `SoftwareBackend`.
///
/// Returns the maximum observed channel error across all non-edge pixels.
unsafe fn verify_gpu_device_conformance(
    gpu: *mut GpuDevice,
    expected_backend: i32,
    label: &str,
    notify_state_after_frame: Option<u32>,
) -> u8 {
    assert!(!gpu.is_null(), "{label}: GPU handle must not be null");
    assert_eq!(
        p2l_gpu_backend(gpu),
        expected_backend,
        "{label}: unexpected p2l_gpu_backend"
    );
    let adapter_ptr = p2l_gpu_adapter_name(gpu);
    assert!(!adapter_ptr.is_null(), "{label}: adapter name must not be null");
    let adapter_name = CStr::from_ptr(adapter_ptr).to_string_lossy().into_owned();
    assert!(!adapter_name.is_empty(), "{label}: adapter name must not be empty");

    let sc = build_showcase_fixture();
    let mut handle = Handle::new(Arc::new(Model::new(sc.rig)));
    for (p, &(pw, ph, ref rgba)) in sc.pages.iter().enumerate() {
        assert!(p2l_render_texture(&mut handle, p as u32, rgba.as_ptr(), pw, ph));
    }

    // Step physics so physics outputs are active.
    p2l_physics_reset(&mut handle);
    for step in 0..20u32 {
        let t = (step as f32) / 20.0;
        p2l_set_parameter(&mut handle, 0, (t * 6.28).sin() * 0.5 + 0.5);
        p2l_update(&mut handle, 1.0 / 60.0);
    }

    let sw = p2l_gpu_create_software();
    assert!(!sw.is_null());

    let gpu_pages: Vec<u32> = sc
        .pages
        .iter()
        .map(|&(pw, ph, ref rgba)| {
            let tid = p2l_gpu_upload_texture(
                gpu,
                rgba.as_ptr(),
                pw,
                ph,
                PIXEL_RGBA8_STRAIGHT,
                false,
                FILTER_BILINEAR,
            );
            assert_ne!(tid, 0, "{label}: upload_texture failed");
            tid
        })
        .collect();
    let sw_pages: Vec<u32> = sc
        .pages
        .iter()
        .map(|&(pw, ph, ref rgba)| {
            p2l_gpu_upload_texture(
                sw,
                rgba.as_ptr(),
                pw,
                ph,
                PIXEL_RGBA8_STRAIGHT,
                false,
                FILTER_BILINEAR,
            )
        })
        .collect();

    let gpu_target = p2l_gpu_target_create(gpu);
    let sw_target = p2l_gpu_target_create(sw);
    assert!(!gpu_target.is_null(), "{label}: target_create failed");
    assert!(!sw_target.is_null());

    let poses: [(&str, [f32; 3]); 3] = [
        ("rest", [0.0, 0.0, 1.0]),
        ("mid", [0.5, 0.5, 1.0]),
        ("extreme", [1.0, 1.0, 1.0]),
    ];
    let viewports: [(&str, u32, u32, f32, f32, f32); 3] = [
        ("fit", CANVAS_W, CANVAS_H, 1.0, 0.0, 0.0),
        ("zoom_tl", 128, 96, 1.5, -4.0, -4.0),
        ("mask_corner", 113, 97, 1.4, -36.0, -42.0),
    ];

    let mut worst_diff_all: u8 = 0;

    for &(pose_name, vals) in &poses {
        for (pi, &v) in vals.iter().enumerate() {
            p2l_set_parameter(&mut handle, pi as u32, v);
        }
        p2l_evaluate(&mut handle);

        for &(vp_name, w, h, scale, ox, oy) in &viewports {
            let mut cpu_px = vec![0u8; (w * h * 4) as usize];
            let xf = [scale, 0.0, 0.0, scale, ox, oy];
            assert!(p2l_render(&mut handle, cpu_px.as_mut_ptr(), w, h, xf.as_ptr(), 0));

            // Exercise 1x, 4x MSAA (fit & odd mask_corner), and 2x SSAA (fit).
            let configs: &[(u32, u32)] = match vp_name {
                "fit" => &[(0, 1), (4, 1), (0, 2)],
                "mask_corner" => &[(0, 1), (4, 1)],
                _ => &[(0, 1)],
            };
            for &(samples, aa_scale) in configs {
                let (mut nt, mut cw, mut ch, mut fmt) = (0u64, 0u32, 0u32, 0i32);
                assert!(
                    p2l_gpu_target_ensure(
                        gpu,
                        gpu_target,
                        w,
                        h,
                        samples,
                        aa_scale,
                        &mut nt,
                        &mut cw,
                        &mut ch,
                        &mut fmt,
                    ),
                    "{label}: target_ensure({w}x{h} s={samples} sc={aa_scale}) failed"
                );
                assert!(cw >= w && ch >= h);

                assert!(
                    p2l_gpu_draw_rig(
                        gpu,
                        gpu_target,
                        &handle,
                        gpu_pages.as_ptr(),
                        gpu_pages.len() as u32,
                        w,
                        h,
                        scale,
                        ox,
                        oy,
                    ),
                    "{label}: draw_rig failed pose={pose_name} vp={vp_name} s={samples} sc={aa_scale}"
                );
                if let Some(state) = notify_state_after_frame {
                    p2l_gpu_target_notify_state(gpu, gpu_target, state);
                }

                let mut got = vec![0u8; (w * h * 4) as usize];
                assert!(
                    p2l_gpu_target_read_pixels(gpu, gpu_target, w, h, got.as_mut_ptr()),
                    "{label}: read_pixels failed pose={pose_name} vp={vp_name} s={samples} sc={aa_scale}"
                );
                let config = (samples, aa_scale);
                let same = draw_through(gpu, gpu_target, &handle, &gpu_pages, [w, h], xf, config, notify_state_after_frame);
                assert!(
                    same == got,
                    "{label}: scale and offset as a matrix changed the frame, pose={pose_name} vp={vp_name} s={samples} sc={aa_scale}"
                );

                // Compare against Software GPU reference at matching aa_scale.
                let (mut snt, mut scw, mut sch, mut sfmt) = (0u64, 0u32, 0u32, 0i32);
                assert!(p2l_gpu_target_ensure(
                    sw,
                    sw_target,
                    w,
                    h,
                    0,
                    aa_scale,
                    &mut snt,
                    &mut scw,
                    &mut sch,
                    &mut sfmt,
                ));
                assert!(p2l_gpu_draw_rig(
                    sw,
                    sw_target,
                    &handle,
                    sw_pages.as_ptr(),
                    sw_pages.len() as u32,
                    w,
                    h,
                    scale,
                    ox,
                    oy,
                ));
                let mut sw_px = vec![0u8; (w * h * 4) as usize];
                assert!(p2l_gpu_target_read_pixels(sw, sw_target, w, h, sw_px.as_mut_ptr()));

                if samples == 0 {
                    let mut gt16_count = 0usize;
                    let mut max_diff = 0u8;
                    let mut worst = (0u32, 0u32, [0u8; 4], [0u8; 4]);
                    for y in 0..h {
                        for x in 0..w {
                            let o = ((y * w + x) * 4) as usize;
                            let r = [sw_px[o], sw_px[o + 1], sw_px[o + 2], sw_px[o + 3]];
                            let g = [got[o], got[o + 1], got[o + 2], got[o + 3]];
                            let d = r[0]
                                .abs_diff(g[0])
                                .max(r[1].abs_diff(g[1]))
                                .max(r[2].abs_diff(g[2]))
                                .max(r[3].abs_diff(g[3]));
                            if d > 16 {
                                gt16_count += 1;
                            }
                            if d > max_diff {
                                max_diff = d;
                                worst = (x, y, r, g);
                            }
                        }
                    }
                    let total_px = (w * h) as usize;
                    let gt16_pct = (gt16_count as f64) * 100.0 / (total_px as f64);
                    assert!(
                        gt16_pct < 1.5,
                        "{label} [{adapter_name}] pose={pose_name} vp={vp_name} sc={aa_scale}: gt16={gt16_count}/{total_px} ({gt16_pct:.2}%), worst={max_diff} at ({},{}) sw={:?} hw={:?}",
                        worst.0, worst.1, worst.2, worst.3
                    );
                } else {
                    // For 4x MSAA: every strict interior pixel (3x3 uniform neighborhood in 1x sw_px)
                    // must match 1x SoftwareGPU tightly, while hardware backends must exhibit real
                    // MSAA edge smoothing on rotated/scaled edges (guarding against silent 1x fallback).
                    let mut interior_bad = 0usize;
                    let mut interior_total = 0usize;
                    let mut edge_diff_count = 0usize;
                    let mut worst = (0u32, 0u32, [0u8; 4], [0u8; 4]);
                    let mut worst_d = 0u8;
                    for y in 1..(h - 1) {
                        for x in 1..(w - 1) {
                            let o = ((y * w + x) * 4) as usize;
                            let r = [sw_px[o], sw_px[o + 1], sw_px[o + 2], sw_px[o + 3]];
                            let g = [got[o], got[o + 1], got[o + 2], got[o + 3]];
                            let d = r[0]
                                .abs_diff(g[0])
                                .max(r[1].abs_diff(g[1]))
                                .max(r[2].abs_diff(g[2]))
                                .max(r[3].abs_diff(g[3]));
                            let mut uniform = true;
                            'nbr: for ny in (y - 1)..=(y + 1) {
                                for nx in (x - 1)..=(x + 1) {
                                    let no = ((ny * w + nx) * 4) as usize;
                                    for c in 0..4 {
                                        if sw_px[no + c].abs_diff(r[c]) > 4 {
                                            uniform = false;
                                            break 'nbr;
                                        }
                                    }
                                }
                            }
                            if uniform {
                                interior_total += 1;
                                if d > 8 {
                                    interior_bad += 1;
                                    if d > worst_d {
                                        worst_d = d;
                                        worst = (x, y, r, g);
                                    }
                                }
                            } else if d > 8 {
                                edge_diff_count += 1;
                            }
                        }
                    }
                    assert!(interior_total > 500, "{label}: expected >500 uniform interior pixels");
                    assert_eq!(
                        interior_bad, 0,
                        "{label} [{adapter_name}] MSAA4 pose={pose_name} vp={vp_name}: {interior_bad}/{interior_total} interior pixels diverged (worst={worst_d} at ({},{}) sw={:?} hw={:?})",
                        worst.0, worst.1, worst.2, worst.3
                    );
                    if expected_backend != BACKEND_SOFTWARE && vp_name == "mask_corner" {
                        assert!(
                            edge_diff_count > 100,
                            "{label} [{adapter_name}] MSAA4 pose={pose_name} vp={vp_name}: only {edge_diff_count} edge pixels smoothed (MSAA may have silently fallen back to 1x!)"
                        );
                    }
                }

                // Semantic checks on fit viewport (must pass on ALL AA modes & ALL adapters!)
                if vp_name == "fit" {
                    // 1. Premultiplied additive glow over alpha=0 transparent canvas
                    let go = ((sc.glow_pixel.1 * w + sc.glow_pixel.0) * 4) as usize;
                    assert_eq!(
                        got[go + 3],
                        0,
                        "{label} [{adapter_name}]: AddPremultiplied over alpha=0 must keep alpha=0, got {:?}",
                        &got[go..go + 4]
                    );
                    assert!(
                        got[go] > 80,
                        "{label} [{adapter_name}]: AddPremultiplied over alpha=0 must keep premul RGB glow, got {:?}",
                        &got[go..go + 4]
                    );

                    // 2. BlendShape drawOrder flip
                    let fo = ((sc.flip_pixel.1 * w + sc.flip_pixel.0) * 4) as usize;
                    if pose_name == "rest" {
                        assert!(
                            got[fo] > 200 && got[fo + 2] < 80,
                            "{label} [{adapter_name}]: rest must show RED on top, got {:?}",
                            &got[fo..fo + 4]
                        );
                    } else if pose_name == "extreme" {
                        assert!(
                            got[fo + 2] > 200 && got[fo] < 80,
                            "{label} [{adapter_name}]: extreme must flip BLUE on top, got {:?}",
                            &got[fo..fo + 4]
                        );
                    }

                    // 3. Direct comparison with CPU p2l_render at 1x on interior sample pixels
                    if samples == 0 && aa_scale == 1 {
                        for &(px, py) in &[sc.glow_pixel, sc.flip_pixel, (60, 68), (34, 120)] {
                            let o = ((py * w + px) * 4) as usize;
                            for c in 0..4 {
                                let d = got[o + c].abs_diff(cpu_px[o + c]);
                                worst_diff_all = worst_diff_all.max(d);
                                assert!(
                                    d <= 4,
                                    "{label} [{adapter_name}] vs CPU pixel ({px},{py}) ch {c} pose={pose_name}: hw={:?} cpu={:?}",
                                    &got[o..o + 4],
                                    &cpu_px[o..o + 4]
                                );
                            }
                        }
                    }
                }
            }
        }
    }

    // Exercise large texture upload + sub-rect update_texture + immediate free (guards PCIe BAR & upload sync)
    {
        let big = [180u8, 90, 60, 255].repeat(512 * 512);
        let tid = p2l_gpu_upload_texture(gpu, big.as_ptr(), 512, 512, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR);
        assert_ne!(tid, 0, "{label} [{adapter_name}]: 512x512 mipmapped upload_texture failed");
        let patch = [40u8, 220, 80, 255].repeat(32 * 32);
        assert!(
            p2l_gpu_update_texture(gpu, tid, 16, 16, 32, 32, patch.as_ptr(), PIXEL_RGBA8_STRAIGHT),
            "{label} [{adapter_name}]: update_texture failed"
        );
        p2l_gpu_free_texture(gpu, tid);
    }

    verify_turned_views(gpu, gpu_target, label, &adapter_name, notify_state_after_frame);
    verify_bound_surface(gpu, gpu_target, label, &adapter_name, notify_state_after_frame);

    // Exercise layered 2D mesh canvas scene pipeline (masks, nested layers, clipped texture quad,
    // dynamic mesh updates across 16 frames).
    verify_canvas_scene_conformance(gpu, sw, gpu_target, sw_target, label, &adapter_name);

    for tid in gpu_pages {
        p2l_gpu_free_texture(gpu, tid);
    }
    for tid in sw_pages {
        p2l_gpu_free_texture(sw, tid);
    }
    p2l_gpu_target_destroy(gpu, gpu_target);
    p2l_gpu_target_destroy(sw, sw_target);
    p2l_gpu_destroy(sw);

    eprintln!("[PASS] {label} | adapter=\"{adapter_name}\" | max_interior_diff={worst_diff_all}");
    worst_diff_all
}

/// Target settings every view is drawn with, as (samples, scale): plain, 4x MSAA, 2x SSAA.
const AA_CONFIGS: [(u32, u32); 3] = [(0, 1), (4, 1), (0, 2)];

/// The frame `p2l_gpu_draw_rig_transform` draws.
#[allow(clippy::too_many_arguments)]
unsafe fn draw_through(
    gpu: *mut GpuDevice,
    target: *mut GpuRenderTarget,
    handle: &Handle,
    pages: &[u32],
    [w, h]: [u32; 2],
    transform: [f32; 6],
    (samples, scale): (u32, u32),
    notify_state_after_frame: Option<u32>,
) -> Vec<u8> {
    let (mut nt, mut cw, mut ch, mut fmt) = (0u64, 0u32, 0u32, 0i32);
    assert!(p2l_gpu_target_ensure(gpu, target, w, h, samples, scale, &mut nt, &mut cw, &mut ch, &mut fmt));
    let count = pages.len() as u32;
    assert!(p2l_gpu_draw_rig_transform(gpu, target, handle, pages.as_ptr(), count, w, h, transform.as_ptr()));
    if let Some(state) = notify_state_after_frame {
        p2l_gpu_target_notify_state(gpu, target, state);
    }
    let mut pixels = vec![0u8; (w * h * 4) as usize];
    assert!(p2l_gpu_target_read_pixels(gpu, target, w, h, pixels.as_mut_ptr()));
    pixels
}

/// A matrix [a, b, c, d] with the offset that puts `pivot` of the canvas at `at` in the image.
fn placed([a, b, c, d]: [f32; 4], [x, y]: [f32; 2], at: [f32; 2]) -> [f32; 6] {
    [a, b, c, d, at[0] - a * x - b * y, at[1] - c * x - d * y]
}

/// Scales by `sx` and `sy`, then turns.
fn turned(degrees: f32, sx: f32, sy: f32) -> [f32; 4] {
    let (sin, cos) = degrees.to_radians().sin_cos();
    [cos * sx, -sin * sy, sin * sx, cos * sy]
}

/// The showcase's canvas and pages around other meshes, which nothing deforms.
fn still_rig(meshes: Vec<Mesh>, parts: Vec<Part>, children: Vec<RenderNode>) -> Rig {
    let showcase = build_showcase_fixture().rig;
    Rig {
        deformers: vec![],
        bones: vec![],
        physics: vec![],
        transform_order: Rig::compute_transform_order(&[], &[]).unwrap(),
        meshes,
        parts,
        render: RenderGroup { children, ..showcase.render },
        ..showcase
    }
}

/// Parts far from the middle of the canvas that share one mask, a group around two of them, and faces culled both
/// ways: a wrong scissor cuts them, a mask reused outside its area clears them, and a wrong facing swaps them.
fn corner_rig() -> Rig {
    let solid = |id: &str, page: i32, [x, y, w, h]: [f32; 4]| {
        base_mesh(id, quad_geom(x, y, w, h, 0.0, 0.0, 1.0, 1.0, false), page, 400.0)
    };
    let mut mask = base_mesh("mask", quad_geom(0.0, 0.0, 240.0, 160.0, 0.1, 0.1, 0.9, 0.9, false), 0, 400.0);
    mask.visible = false;
    mask.culling = true;
    let mut front = solid("front", 1, [8.0, 8.0, 60.0, 40.0]);
    front.culling = true;
    let mut back = base_mesh("back", quad_geom(170.0, 8.0, 60.0, 40.0, 0.0, 0.0, 1.0, 1.0, true), 2, 400.0);
    back.culling = true;
    let mut corner = solid("corner", 3, [-6.0, 110.0, 40.0, 56.0]);
    corner.masked_by = vec![0];
    let mut side = solid("side", 4, [150.0, 60.0, 80.0, 50.0]);
    side.masked_by = vec![0];
    side.culling = true;
    let mut over = solid("over", 1, [170.0, 70.0, 30.0, 25.0]);
    over.masked_by = vec![0];
    over.invert_mask = true;
    over.blend = 12; // Overlay
    let meshes = vec![
        mask, front, back, corner, side, over,
        solid("grouped_top", 2, [90.0, 10.0, 50.0, 30.0]),
        solid("grouped_bottom", 3, [100.0, 120.0, 60.0, 34.0]),
    ];
    let composite = Composite {
        blend: 0,
        alpha_blend: 0,
        masked_by: vec![0],
        masked_by_parts: vec![],
        invert_mask: false,
        opacity: 0.8,
        multiply: [1.0; 3],
        screen: [0.0; 3],
    };
    let parts = vec![Part {
        id: "Group".into(),
        name: "Group".into(),
        visible: true,
        sketch: false,
        group_mode: 2,
        draw_order: 400,
        children: vec![Child::Mesh(6), Child::Mesh(7)],
        channels: vec![],
        composite: composite.clone(),
        shapes: vec![],
    }];
    let mut children: Vec<RenderNode> = (1..6).map(RenderNode::Mesh).collect();
    children.push(RenderNode::Group(RenderGroup {
        part: Some(0),
        draw_order: 400,
        channels: vec![],
        composite: Some(composite),
        children: vec![RenderNode::Mesh(6), RenderNode::Mesh(7)],
    }));
    still_rig(meshes, parts, children)
}

/// Name, image size and matrix of views that one scale and an offset cannot give, turned or not.
fn turned_views() -> [(&'static str, [u32; 2], [f32; 6]); 10] {
    let middle = [CANVAS_W as f32 / 2.0, CANVAS_H as f32 / 2.0];
    [
        ("30 degrees", [288, 260], placed(turned(30.0, 1.0, 1.0), middle, [144.0, 130.0])),
        ("90 degrees", [160, 240], placed(turned(90.0, 1.0, 1.0), middle, [80.0, 120.0])),
        ("-135 degrees at 0.8", [230, 230], placed(turned(-135.0, 0.8, 0.8), middle, [115.0, 115.0])),
        ("20 degrees, cut by the frame", [120, 100], placed(turned(20.0, 1.0, 1.0), middle, [30.0, 80.0])),
        ("30 degrees, mirrored", [288, 260], placed(turned(30.0, -1.0, 1.0), middle, [144.0, 130.0])),
        // Not mirrored, though the two scales on its diagonal have opposite signs.
        ("skewed", [300, 216], placed([0.7, -0.8, 0.8, -0.1], middle, [150.0, 108.0])),
        ("sheared along x", [320, 160], placed([1.0, 0.5, 0.0, 1.0], middle, [160.0, 80.0])),
        ("sheared along y", [240, 280], placed([1.0, 0.0, 0.5, 1.0], middle, [120.0, 140.0])),
        // These two are not turned at all.
        ("mirrored", [240, 160], placed([-1.0, 0.0, 0.0, 1.0], middle, middle)),
        ("stretched", [300, 120], placed([1.2, 0.0, 0.0, 0.7], middle, [150.0, 60.0])),
    ]
}

/// The rigs turned views draw, each posed and holding its pages.
unsafe fn turned_rigs() -> [(&'static str, Handle); 2] {
    let pages = build_showcase_fixture().pages;
    [("showcase", build_showcase_fixture().rig), ("corners", corner_rig())].map(|(name, rig)| {
        let mut handle = Handle::new(Arc::new(Model::new(rig)));
        for (p, (w, h, rgba)) in pages.iter().enumerate() {
            assert!(p2l_render_texture(&mut handle, p as u32, rgba.as_ptr(), *w, *h));
        }
        for (parameter, value) in [(0, 0.5), (1, 0.5), (2, 1.0)] {
            p2l_set_parameter(&mut handle, parameter, value);
        }
        p2l_evaluate(&mut handle);
        (name, handle)
    })
}

/// What `p2l_render` draws of every rig and view, once at the image's size and once averaged down from twice that.
fn turned_references() -> &'static Vec<Vec<[Vec<u8>; 2]>> {
    static REFERENCES: OnceLock<Vec<Vec<[Vec<u8>; 2]>>> = OnceLock::new();
    REFERENCES.get_or_init(|| unsafe {
        let draw = |handle: &mut Handle, [w, h]: [u32; 2], transform: [f32; 6]| {
            let mut pixels = vec![0u8; (w * h * 4) as usize];
            assert!(p2l_render(handle, pixels.as_mut_ptr(), w, h, transform.as_ptr(), 0));
            pixels
        };
        let of_rig = |(_, mut handle): (&str, Handle)| {
            turned_views()
                .iter()
                .map(|&(_, [w, h], transform)| {
                    let double = draw(&mut handle, [w * 2, h * 2], transform.map(|v| v * 2.0));
                    let row = (w * 8) as usize;
                    let averaged = (0..(w * h * 4) as usize)
                        .map(|i| {
                            let (x, y, channel) = (i / 4 % w as usize, i / 4 / w as usize, i % 4);
                            let at = y * 2 * row + x * 8 + channel;
                            let sum: u32 = [at, at + 4, at + row, at + row + 4].iter().map(|&o| double[o] as u32).sum();
                            ((sum + 2) / 4) as u8
                        })
                        .collect();
                    [draw(&mut handle, [w, h], transform), averaged]
                })
                .collect()
        };
        turned_rigs().into_iter().map(of_rig).collect()
    })
}

/// How many pixels `want` paints, and how many of the frame are more than 16 of 255 away from it. MSAA mixes the colors
/// that meet in a pixel, so with `mixed` a pixel may have any color between those around it in `want`.
fn count_strays(got: &[u8], want: &[u8], [w, h]: [u32; 2], mixed: bool) -> (usize, usize) {
    let (w, h) = (w as usize, h as usize);
    let reach = usize::from(mixed);
    let (mut painted, mut strays) = (0, 0);
    for y in 0..h {
        for x in 0..w {
            let at = (y * w + x) * 4;
            painted += usize::from(want[at..at + 4] != [0; 4]);
            strays += usize::from((0..4).any(|channel| {
                let (mut low, mut high) = (255u8, 0u8);
                for ny in y.saturating_sub(reach)..=(y + reach).min(h - 1) {
                    for nx in x.saturating_sub(reach)..=(x + reach).min(w - 1) {
                        let near = want[(ny * w + nx) * 4 + channel];
                        (low, high) = (low.min(near), high.max(near));
                    }
                }
                let value = got[at + channel];
                value < low.saturating_sub(16) || value > high.saturating_add(16)
            }));
        }
    }
    (painted, strays)
}

/// Compares turned, mirrored and skewed views with `p2l_render`. `SoftwareBackend` cannot be the reference here: it gets
/// its scissors and cull modes from the code all backends share, and with them that code's mistakes.
unsafe fn verify_turned_views(
    gpu: *mut GpuDevice,
    target: *mut GpuRenderTarget,
    label: &str,
    adapter_name: &str,
    notify_state_after_frame: Option<u32>,
) {
    let pages: Vec<u32> = build_showcase_fixture()
        .pages
        .iter()
        .map(|(w, h, rgba)| {
            p2l_gpu_upload_texture(gpu, rgba.as_ptr(), *w, *h, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR)
        })
        .collect();
    for ((rig, handle), references) in turned_rigs().iter().zip(turned_references()) {
        for ((view, size, transform), [plain, averaged]) in turned_views().into_iter().zip(references) {
            for config @ (samples, scale) in AA_CONFIGS {
                let got = draw_through(gpu, target, handle, &pages, size, transform, config, notify_state_after_frame);
                let want = if scale == 2 { averaged } else { plain };
                let (painted, strays) = count_strays(&got, want, size, samples > 0);
                assert!(painted > 2000, "{rig}, {view}: p2l_render paints only {painted} pixels");
                assert!(
                    strays * 100 < painted,
                    "{label} [{adapter_name}] {rig}, {view}, s={samples} sc={scale}: {strays} of {painted} pixels differ from p2l_render"
                );
            }
        }
    }
    for id in pages {
        p2l_gpu_free_texture(gpu, id);
    }
}

/// Draws a mesh in perspective that shows a bound texture, a color in each quarter of it. Each color has to be where
/// `p2l_surface_uv_to_screen` and the matrix put it, and a quarter turn has to turn the upright picture exactly.
unsafe fn verify_bound_surface(
    gpu: *mut GpuDevice,
    target: *mut GpuRenderTarget,
    label: &str,
    adapter_name: &str,
    notify_state_after_frame: Option<u32>,
) {
    const SIDE: u32 = 96;
    const QUARTERS: [[u8; 4]; 4] = [[230, 40, 30, 255], [40, 210, 60, 255], [50, 70, 240, 255], [240, 220, 40, 255]];
    let mut screen = base_mesh("screen", quad_geom(0.0, 0.0, 1.0, 1.0, 0.0, 0.0, 1.0, 1.0, false), 3, 400.0);
    // Off whole pixels by 1/32, no edge runs through a sample of any target setting. There a turn could reverse what the
    // fill rule decides.
    screen.geometry.as_mut().unwrap().positions =
        [20.0, 14.0, 80.0, 22.0, 14.0, 70.0, 70.0, 84.0].map(|v| v + 1.0 / 32.0).to_vec();
    let mut rig = still_rig(vec![screen], vec![], vec![RenderNode::Mesh(0)]);
    rig.extensions.surfaces = vec![DynamicSurface {
        id: "Screen".into(),
        mesh: 0,
        corners_uv: [[0.0, 0.0], [1.0, 0.0], [1.0, 1.0], [0.0, 1.0]],
    }];
    let mut handle = Handle::new(Arc::new(Model::new(rig)));
    p2l_evaluate(&mut handle);

    let art = make_solid_page(255, 255, 255, 255);
    let art = p2l_gpu_upload_texture(gpu, art.as_ptr(), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR);
    let shown: Vec<u8> = (0..64).flat_map(|i| QUARTERS[i / 32 * 2 + i % 8 / 4]).collect();
    let shown = p2l_gpu_upload_texture(gpu, shown.as_ptr(), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR);
    assert!(art != 0 && shown != 0);

    let middle = [SIDE as f32 / 2.0; 2];
    let quarter_turn = [0.0, -1.0, 1.0, 0.0, SIDE as f32, 0.0];
    let views = [
        ("upright", [1.0, 0.0, 0.0, 1.0, 0.0, 0.0]),
        ("90 degrees", quarter_turn),
        ("30 degrees", placed(turned(30.0, 1.0, 1.0), middle, middle)),
        ("-135 degrees at 0.8", placed(turned(-135.0, 0.8, 0.8), middle, middle)),
        ("30 degrees, mirrored", placed(turned(30.0, -1.0, 1.0), middle, middle)),
    ];
    for flip_y in [false, true] {
        assert!(p2l_surface_bind_texture(&mut handle, 0, shown as u64, 8, 8, flip_y));
        for config @ (samples, scale) in AA_CONFIGS {
            let at = |x: usize, y: usize| (y * SIDE as usize + x) * 4;
            let mut upright = vec![];
            for (view, transform) in views {
                let what = format!("{label} [{adapter_name}] surface, {view}, flip_y={flip_y} s={samples} sc={scale}");
                let got = draw_through(
                    gpu, target, &handle, &[0, 0, 0, art], [SIDE; 2], transform, config, notify_state_after_frame,
                );
                for (quarter, color) in QUARTERS.iter().enumerate() {
                    let u = 0.25 + 0.5 * (quarter % 2) as f32;
                    let v = if (quarter >= 2) != flip_y { 0.75 } else { 0.25 };
                    let (mut x, mut y) = (0.0, 0.0);
                    assert!(p2l_surface_uv_to_screen(&handle, 0, u, v, &mut x, &mut y));
                    let [a, b, c, d, tx, ty] = transform;
                    let (x, y) = (a * x + b * y + tx, c * x + d * y + ty);
                    let o = at(x as usize, y as usize);
                    let pixel = &got[o..o + 4];
                    assert!(pixel.iter().zip(color).all(|(p, c)| p.abs_diff(*c) <= 2), "{what}: {pixel:?}, not {color:?}");
                }
                if view == "upright" {
                    upright = got;
                } else if transform == quarter_turn {
                    let last = SIDE as usize - 1;
                    let worst = (0..SIDE as usize * SIDE as usize)
                        .map(|i| (i % SIDE as usize, i / SIDE as usize))
                        .flat_map(|(x, y)| (0..4).map(move |channel| (at(x, y) + channel, at(last - y, x) + channel)))
                        .map(|(before, after)| upright[before].abs_diff(got[after]))
                        .max();
                    assert!(worst <= Some(2), "{what}: {worst:?} away from the turned upright picture");
                }
            }
        }
    }
    p2l_gpu_free_texture(gpu, shown);
    p2l_gpu_free_texture(gpu, art);
}

unsafe fn verify_canvas_scene_conformance(
    gpu: *mut GpuDevice,
    sw: *mut GpuDevice,
    gpu_target: *mut p2l_runtime::gpu::GpuRenderTarget,
    sw_target: *mut p2l_runtime::gpu::GpuRenderTarget,
    label: &str,
    adapter_name: &str,
) {
    let red = [200u8, 40, 40, 255].repeat(16 * 16);
    let green = [40u8, 200, 60, 220].repeat(16 * 16);
    let blue = [40u8, 80, 220, 200].repeat(16 * 16);
    let mut mask = vec![0u8; 16 * 16 * 4];
    for y in 0..16usize {
        for x in 0..16usize {
            let i = (y * 16 + x) * 4;
            let a = if x < 8 { 255 } else { 0 };
            mask[i..i + 4].copy_from_slice(&[255, 255, 255, a]);
        }
    }

    let g_r = p2l_gpu_upload_texture(gpu, red.as_ptr(), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST);
    let g_g = p2l_gpu_upload_texture(gpu, green.as_ptr(), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST);
    let g_b = p2l_gpu_upload_texture(gpu, blue.as_ptr(), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST);
    let g_m = p2l_gpu_upload_texture(gpu, mask.as_ptr(), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST);

    let s_r = p2l_gpu_upload_texture(sw, red.as_ptr(), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST);
    let s_g = p2l_gpu_upload_texture(sw, green.as_ptr(), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST);
    let s_b = p2l_gpu_upload_texture(sw, blue.as_ptr(), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST);
    let s_m = p2l_gpu_upload_texture(sw, mask.as_ptr(), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST);

    let full_pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
    let inner_pos = [8.0f32, 8.0, 56.0, 8.0, 8.0, 56.0, 56.0, 56.0];
    let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
    let idx = [0u32, 2, 1, 1, 2, 3];
    assert!(p2l_gpu_sync_mesh(gpu, 1, full_pos.as_ptr(), 8, uvs.as_ptr(), 8, idx.as_ptr(), 6));
    assert!(p2l_gpu_sync_mesh(gpu, 2, inner_pos.as_ptr(), 8, uvs.as_ptr(), 8, idx.as_ptr(), 6));
    assert!(p2l_gpu_sync_mesh(sw, 1, full_pos.as_ptr(), 8, uvs.as_ptr(), 8, idx.as_ptr(), 6));
    assert!(p2l_gpu_sync_mesh(sw, 2, inner_pos.as_ptr(), 8, uvs.as_ptr(), 8, idx.as_ptr(), 6));

    let (mut nt, mut cw, mut ch, mut fmt) = (0u64, 0u32, 0u32, 0i32);
    assert!(p2l_gpu_target_ensure(gpu, gpu_target, 64, 64, 0, 1, &mut nt, &mut cw, &mut ch, &mut fmt));
    assert!(p2l_gpu_target_ensure(sw, sw_target, 64, 64, 0, 1, &mut nt, &mut cw, &mut ch, &mut fmt));

    let build_scene = |t_r: u32, t_g: u32, t_b: u32, t_m: u32| -> Vec<u32> {
        let mut c = Vec::new();
        // Base tinted leaf
        c.extend_from_slice(&[CMD_DRAW_LEAF, 1, t_r, 0, 0, LEAF_FLAG_HAS_TINT]);
        c.push(1.0f32.to_bits());
        c.extend_from_slice(&[1.0f32.to_bits(); 3]);
        c.extend_from_slice(&[0.0f32.to_bits(); 3]);
        for f in [0.1f32, 0.2, 0.3, 0.35] {
            c.push(f.to_bits());
        }
        c.push(0);
        // Inverted-mask leaf
        c.extend_from_slice(&[CMD_DRAW_LEAF, 1, t_g, 0, 0, LEAF_FLAG_INVERT_MASK]);
        c.push(0.8f32.to_bits());
        c.extend_from_slice(&[1.0f32.to_bits(); 3]);
        c.extend_from_slice(&[0.0f32.to_bits(); 3]);
        c.extend_from_slice(&[1, 1, t_m]);
        // Nested inverted-mask isolated group
        c.extend_from_slice(&[CMD_BEGIN_GROUP, 10, 0, GROUP_FLAG_INVERT_MASK]);
        c.push(0.85f32.to_bits());
        c.extend_from_slice(&[1.0f32.to_bits(); 3]);
        c.extend_from_slice(&[0.0f32.to_bits(); 3]);
        c.extend_from_slice(&[1, 1, t_m]);
        c.extend_from_slice(&[CMD_DRAW_LEAF, 2, t_b, 0, 0, 0]);
        c.push(1.0f32.to_bits());
        c.extend_from_slice(&[1.0f32.to_bits(); 3]);
        c.extend_from_slice(&[0.0f32.to_bits(); 3]);
        c.push(0);
        c.push(CMD_END_GROUP);
        c
    };

    // Dynamic deformation over 16 consecutive frames
    let gpu_cmds = build_scene(g_r, g_g, g_b, g_m);
    let sw_cmds = build_scene(s_r, s_g, s_b, s_m);
    let id_xf = [1.0f32, 0.0, 1.0, 0.0];
    for frame in 0..16u32 {
        let dx = (frame % 4) as f32;
        let dyn_pos = [8.0 + dx, 8.0, 56.0 + dx, 8.0, 8.0 + dx, 56.0, 56.0 + dx, 56.0];
        assert!(p2l_gpu_sync_mesh(gpu, 2, dyn_pos.as_ptr(), 8, ptr::null(), 0, ptr::null(), 0));
        assert!(p2l_gpu_sync_mesh(sw, 2, dyn_pos.as_ptr(), 8, ptr::null(), 0, ptr::null(), 0));
        assert!(p2l_gpu_draw_canvas_scene(gpu, gpu_target, 64, 64, id_xf.as_ptr(), gpu_cmds.as_ptr(), gpu_cmds.len()));
    }
    assert!(p2l_gpu_draw_canvas_scene(sw, sw_target, 64, 64, id_xf.as_ptr(), sw_cmds.as_ptr(), sw_cmds.len()));

    let mut g_px = vec![0u8; 64 * 64 * 4];
    let mut s_px = vec![0u8; 64 * 64 * 4];
    assert!(p2l_gpu_target_read_pixels(gpu, gpu_target, 64, 64, g_px.as_mut_ptr()));
    assert!(p2l_gpu_target_read_pixels(sw, sw_target, 64, 64, s_px.as_mut_ptr()));

    for &(px, py) in &[(4usize, 4usize), (16, 32), (48, 32), (16, 16)] {
        let off = (py * 64 + px) * 4;
        for c in 0..4 {
            let diff = g_px[off + c].abs_diff(s_px[off + c]);
            assert!(
                diff <= 5,
                "{label} [{adapter_name}] canvas_scene pixel ({px},{py}) ch {c}: hw={:?} sw={:?}",
                &g_px[off..off + 4],
                &s_px[off..off + 4]
            );
        }
    }

    // Clipped TextureQuad
    let green_patch = [0u8, 255, 0, 255].repeat(4);
    let g_paint = p2l_gpu_upload_texture(gpu, ptr::null(), 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST);
    assert_ne!(g_paint, 0);
    assert!(p2l_gpu_update_texture(gpu, g_paint, 0, 0, 2, 2, green_patch.as_ptr(), PIXEL_RGBA8_PREMUL));
    assert!(p2l_gpu_target_ensure(gpu, gpu_target, 32, 32, 0, 1, &mut nt, &mut cw, &mut ch, &mut fmt));
    let mut ov = Vec::new();
    ov.extend_from_slice(&[CMD_TEXTURE_QUAD, g_paint, QUAD_FLAG_NEAREST_MAG, 1.0f32.to_bits()]);
    for &v in &[0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0] { ov.push(v.to_bits()); }
    for &v in &[0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0] { ov.push(v.to_bits()); }
    ov.push(1);
    for &v in &[12.0f32, 12.0, 15.0, 15.0] { ov.push(v.to_bits()); }
    assert!(p2l_gpu_draw_canvas_scene(gpu, gpu_target, 32, 32, id_xf.as_ptr(), ov.as_ptr(), ov.len()));
    let mut ov_px = vec![0u8; 32 * 32 * 4];
    assert!(p2l_gpu_target_read_pixels(gpu, gpu_target, 32, 32, ov_px.as_mut_ptr()));
    assert_eq!(&ov_px[(19 * 32 + 19) * 4..(19 * 32 + 19) * 4 + 4], &[0, 0, 0, 0], "{label} [{adapter_name}] outside clip rect");
    assert_eq!(&ov_px[(13 * 32 + 13) * 4..(13 * 32 + 13) * 4 + 4], &[0, 255, 0, 255], "{label} [{adapter_name}] clipped texture quad");

    p2l_gpu_free_mesh(gpu, 1);
    p2l_gpu_free_mesh(gpu, 2);
    p2l_gpu_free_mesh(sw, 1);
    p2l_gpu_free_mesh(sw, 2);
    for tid in [g_r, g_g, g_b, g_m, g_paint] {
        p2l_gpu_free_texture(gpu, tid);
    }
    for tid in [s_r, s_g, s_b, s_m] {
        p2l_gpu_free_texture(sw, tid);
    }
}

// =============================================================================
// 1. CPU + Software GPU Baseline Test
// =============================================================================

/// The turned views are only as good as `p2l_render`. Should it cull the wrong faces, and the GPU the same ones, their
/// comparison would not tell. But a matrix scales every area by its determinant, so missing or extra faces show.
#[test]
fn the_area_p2l_render_paints_follows_the_determinant_of_the_matrix() {
    for (rig, references) in turned_references().iter().enumerate() {
        let mut unscaled = None;
        for ((view, _, [a, b, c, d, ..]), [plain, _]) in turned_views().into_iter().zip(references) {
            if view.contains("cut by the frame") {
                continue;
            }
            let painted = plain.chunks_exact(4).filter(|p| *p != [0; 4]).count();
            let area = painted as f32 / (a * d - b * c).abs();
            let expected = *unscaled.get_or_insert(area);
            assert!((area / expected - 1.0).abs() < 0.03, "rig {rig}, {view}: {area} canvas pixels instead of {expected}");
        }
    }
}

#[cfg(feature = "gpu-software")]
#[test]
fn cpu_and_software_gpu_baseline_conformance() {
    unsafe {
        let gpu = p2l_gpu_create_software();
        verify_gpu_device_conformance(gpu, BACKEND_SOFTWARE, "SoftwareGPU", None);
        p2l_gpu_destroy(gpu);
    }
}

// =============================================================================
// 2. Vulkan: Enumerate & Test EVERY Physical Device (Dual-GPU / NVIDIA / Intel / Lavapipe)
// =============================================================================

#[cfg(all(not(target_arch = "wasm32"), feature = "gpu-software", feature = "gpu-vulkan"))]
#[test]
fn all_vulkan_physical_devices_conformance_and_lifecycle() {
    let _turn = driver_turn::DriverTurn::take();

    #[cfg(target_os = "windows")]
    #[link(name = "kernel32", kind = "dylib")]
    extern "system" {
        fn LoadLibraryExA(name: *const c_char, hfile: *mut c_void, flags: u32) -> *mut c_void;
        fn GetProcAddress(hmod: *mut c_void, name: *const c_char) -> *mut c_void;
        fn FreeLibrary(hmod: *mut c_void) -> i32;
    }

    #[cfg(unix)]
    #[cfg_attr(
        any(target_os = "linux", target_os = "android", target_env = "ohos"),
        link(name = "dl")
    )]
    extern "C" {
        fn dlopen(filename: *const c_char, flags: i32) -> *mut c_void;
        fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
        fn dlclose(handle: *mut c_void) -> i32;
    }

    type VkInstance = *mut c_void;
    type VkPhysicalDevice = *mut c_void;
    type VkDevice = *mut c_void;
    type VkQueue = *mut c_void;
    type VkResult = i32;
    type PFN_gipa = unsafe extern "system" fn(VkInstance, *const c_char) -> *const c_void;
    type PFN_gdpa = unsafe extern "system" fn(VkDevice, *const c_char) -> *const c_void;

    #[repr(C)]
    struct VkApplicationInfo {
        sType: u32,
        pNext: *const c_void,
        pApplicationName: *const c_char,
        applicationVersion: u32,
        pEngineName: *const c_char,
        engineVersion: u32,
        apiVersion: u32,
    }
    #[repr(C)]
    struct VkInstanceCreateInfo {
        sType: u32,
        pNext: *const c_void,
        flags: u32,
        pApplicationInfo: *const VkApplicationInfo,
        enabledLayerCount: u32,
        ppEnabledLayerNames: *const *const c_char,
        enabledExtensionCount: u32,
        ppEnabledExtensionNames: *const *const c_char,
    }
    #[repr(C)]
    #[derive(Clone, Copy)]
    struct VkExtensionProperties {
        extensionName: [c_char; 256],
        specVersion: u32,
    }
    #[repr(C)]
    #[derive(Clone, Copy)]
    struct VkQueueFamilyProperties {
        queueFlags: u32,
        queueCount: u32,
        timestampValidBits: u32,
        minGranularity: [u32; 3],
    }
    #[repr(C)]
    struct VkPhysicalDevicePropertiesPrefix {
        apiVersion: u32,
        driverVersion: u32,
        vendorID: u32,
        deviceID: u32,
        deviceType: u32,
        deviceName: [c_char; 256],
        _rest: [u8; 1024],
    }
    #[repr(C)]
    struct VkDeviceQueueCreateInfo {
        sType: u32,
        pNext: *const c_void,
        flags: u32,
        queueFamilyIndex: u32,
        queueCount: u32,
        pQueuePriorities: *const f32,
    }
    #[repr(C)]
    struct VkDeviceCreateInfo {
        sType: u32,
        pNext: *const c_void,
        flags: u32,
        queueCreateInfoCount: u32,
        pQueueCreateInfos: *const VkDeviceQueueCreateInfo,
        enabledLayerCount: u32,
        ppEnabledLayerNames: *const *const c_char,
        enabledExtensionCount: u32,
        ppEnabledExtensionNames: *const *const c_char,
        pEnabledFeatures: *const c_void,
    }

    unsafe {
        // 1. Validate error handling on bad VulkanInit (must never crash/unload prematurely).
        let mut err = [0 as c_char; 256];
        let bad_init = VulkanInit {
            struct_size: 4,
            graphics_queue_family: 0,
            instance: 0,
            physical_device: 0,
            device: 0,
            graphics_queue: 0,
            get_instance_proc_addr: ptr::null(),
        };
        assert!(p2l_gpu_create_vulkan(&bad_init, err.as_mut_ptr(), err.len()).is_null());

        // 2. Load system Vulkan loader dynamically.
        let lib: *mut c_void = {
            #[cfg(target_os = "windows")]
            {
                LoadLibraryExA(c"vulkan-1.dll".as_ptr(), ptr::null_mut(), 0x0000_1000)
            }
            #[cfg(target_os = "macos")]
            {
                let mut h = ptr::null_mut();
                for name in [
                    c"libvulkan.1.dylib",
                    c"/opt/homebrew/lib/libvulkan.1.dylib",
                    c"/usr/local/lib/libvulkan.1.dylib",
                    c"libMoltenVK.dylib",
                ] {
                    h = dlopen(name.as_ptr(), 2 | 4);
                    if !h.is_null() {
                        break;
                    }
                }
                h
            }
            #[cfg(all(unix, not(target_os = "macos")))]
            {
                let h = dlopen(c"libvulkan.so.1".as_ptr(), 2);
                if !h.is_null() {
                    h
                } else {
                    dlopen(c"libvulkan.so".as_ptr(), 2)
                }
            }
        };

        if lib.is_null() {
            assert!(
                !env_flag("P2L_REQUIRE_VULKAN") && env_min("P2L_MIN_VULKAN_HW_GPUS") == 0,
                "Vulkan loader not found but Vulkan testing was required"
            );
            eprintln!("[SKIP] Vulkan loader not installed on this host");
            return;
        }

        let gipa_raw: *const c_void = {
            #[cfg(target_os = "windows")]
            {
                GetProcAddress(lib, c"vkGetInstanceProcAddr".as_ptr()) as *const c_void
            }
            #[cfg(unix)]
            {
                dlsym(lib, c"vkGetInstanceProcAddr".as_ptr()) as *const c_void
            }
        };
        assert!(!gipa_raw.is_null(), "vkGetInstanceProcAddr missing");
        let gipa: PFN_gipa = std::mem::transmute(gipa_raw);

        let enum_inst_ext: Option<
            unsafe extern "system" fn(*const c_char, *mut u32, *mut VkExtensionProperties) -> VkResult,
        > = {
            let p = gipa(ptr::null_mut(), c"vkEnumerateInstanceExtensionProperties".as_ptr());
            (!p.is_null()).then(|| std::mem::transmute(p))
        };
        let mut inst_exts: Vec<*const c_char> = Vec::new();
        let mut inst_flags = 0u32;
        if let Some(f) = enum_inst_ext {
            let mut n = 0u32;
            if f(ptr::null(), &mut n, ptr::null_mut()) == 0 && n > 0 {
                let mut exts = vec![std::mem::zeroed::<VkExtensionProperties>(); n as usize];
                if f(ptr::null(), &mut n, exts.as_mut_ptr()) == 0 {
                    for e in &exts[..n as usize] {
                        let s = CStr::from_ptr(e.extensionName.as_ptr());
                        if s == c"VK_KHR_portability_enumeration" {
                            inst_exts.push(c"VK_KHR_portability_enumeration".as_ptr());
                            inst_flags |= 1;
                        } else if s == c"VK_KHR_get_physical_device_properties2" {
                            inst_exts.push(c"VK_KHR_get_physical_device_properties2".as_ptr());
                        }
                    }
                }
            }
        }

        let create_inst: unsafe extern "system" fn(
            *const VkInstanceCreateInfo,
            *const c_void,
            *mut VkInstance,
        ) -> VkResult = std::mem::transmute(gipa(ptr::null_mut(), c"vkCreateInstance".as_ptr()));
        let app_info = VkApplicationInfo {
            sType: 0,
            pNext: ptr::null(),
            pApplicationName: c"p2l-multi-gpu-test".as_ptr(),
            applicationVersion: 1,
            pEngineName: c"p2l".as_ptr(),
            engineVersion: 1,
            apiVersion: (1 << 22) | (1 << 12),
        };
        let inst_ci = VkInstanceCreateInfo {
            sType: 1,
            pNext: ptr::null(),
            flags: inst_flags,
            pApplicationInfo: &app_info,
            enabledLayerCount: 0,
            ppEnabledLayerNames: ptr::null(),
            enabledExtensionCount: inst_exts.len() as u32,
            ppEnabledExtensionNames: if inst_exts.is_empty() { ptr::null() } else { inst_exts.as_ptr() },
        };
        let mut inst: VkInstance = ptr::null_mut();
        let res = create_inst(&inst_ci, ptr::null(), &mut inst);
        if res != 0 || inst.is_null() {
            assert!(
                !env_flag("P2L_REQUIRE_VULKAN") && env_min("P2L_MIN_VULKAN_HW_GPUS") == 0,
                "vkCreateInstance failed (VkResult={res})"
            );
            #[cfg(target_os = "windows")]
            { let _ = FreeLibrary(lib); }
            #[cfg(unix)]
            { let _ = dlclose(lib); }
            return;
        }

        let destroy_inst: unsafe extern "system" fn(VkInstance, *const c_void) =
            std::mem::transmute(gipa(inst, c"vkDestroyInstance".as_ptr()));
        let enum_phys: unsafe extern "system" fn(VkInstance, *mut u32, *mut VkPhysicalDevice) -> VkResult =
            std::mem::transmute(gipa(inst, c"vkEnumeratePhysicalDevices".as_ptr()));
        let get_props: unsafe extern "system" fn(VkPhysicalDevice, *mut VkPhysicalDevicePropertiesPrefix) =
            std::mem::transmute(gipa(inst, c"vkGetPhysicalDeviceProperties".as_ptr()));
        let get_qfams: unsafe extern "system" fn(VkPhysicalDevice, *mut u32, *mut VkQueueFamilyProperties) =
            std::mem::transmute(gipa(inst, c"vkGetPhysicalDeviceQueueFamilyProperties".as_ptr()));
        let enum_dev_ext: unsafe extern "system" fn(
            VkPhysicalDevice,
            *const c_char,
            *mut u32,
            *mut VkExtensionProperties,
        ) -> VkResult = std::mem::transmute(gipa(inst, c"vkEnumerateDeviceExtensionProperties".as_ptr()));
        let create_dev: unsafe extern "system" fn(
            VkPhysicalDevice,
            *const VkDeviceCreateInfo,
            *const c_void,
            *mut VkDevice,
        ) -> VkResult = std::mem::transmute(gipa(inst, c"vkCreateDevice".as_ptr()));
        let gdpa: PFN_gdpa = std::mem::transmute(gipa(inst, c"vkGetDeviceProcAddr".as_ptr()));

        let mut pd_count = 0u32;
        let _ = enum_phys(inst, &mut pd_count, ptr::null_mut());
        let mut pds = vec![ptr::null_mut(); pd_count as usize];
        if pd_count > 0 {
            assert_eq!(enum_phys(inst, &mut pd_count, pds.as_mut_ptr()), 0);
        }

        let mut tested_total = 0usize;
        let mut tested_hw = 0usize;

        for (idx, &pd) in pds[..pd_count as usize].iter().enumerate() {
            if pd.is_null() {
                continue;
            }
            let mut props = std::mem::zeroed::<VkPhysicalDevicePropertiesPrefix>();
            get_props(pd, &mut props);
            let dev_name = CStr::from_ptr(props.deviceName.as_ptr())
                .to_string_lossy()
                .into_owned();
            let type_str = match props.deviceType {
                1 => "Integrated",
                2 => "Discrete",
                3 => "Virtual",
                4 => "CPU",
                _ => "Other",
            };

            let mut qn = 0u32;
            get_qfams(pd, &mut qn, ptr::null_mut());
            if qn == 0 {
                continue;
            }
            let mut qprops = vec![std::mem::zeroed::<VkQueueFamilyProperties>(); qn as usize];
            get_qfams(pd, &mut qn, qprops.as_mut_ptr());
            let Some(qfam) = qprops[..qn as usize]
                .iter()
                .position(|q| q.queueCount > 0 && (q.queueFlags & 1) != 0)
            else {
                continue;
            };

            let mut dev_exts: Vec<*const c_char> = Vec::new();
            let mut ext_n = 0u32;
            if enum_dev_ext(pd, ptr::null(), &mut ext_n, ptr::null_mut()) == 0 && ext_n > 0 {
                let mut exts = vec![std::mem::zeroed::<VkExtensionProperties>(); ext_n as usize];
                if enum_dev_ext(pd, ptr::null(), &mut ext_n, exts.as_mut_ptr()) == 0 {
                    for e in &exts[..ext_n as usize] {
                        if CStr::from_ptr(e.extensionName.as_ptr()) == c"VK_KHR_portability_subset" {
                            dev_exts.push(c"VK_KHR_portability_subset".as_ptr());
                            break;
                        }
                    }
                }
            }

            let prio = 1.0f32;
            let qci = VkDeviceQueueCreateInfo {
                sType: 2,
                pNext: ptr::null(),
                flags: 0,
                queueFamilyIndex: qfam as u32,
                queueCount: 1,
                pQueuePriorities: &prio,
            };
            let dci = VkDeviceCreateInfo {
                sType: 3,
                pNext: ptr::null(),
                flags: 0,
                queueCreateInfoCount: 1,
                pQueueCreateInfos: &qci,
                enabledLayerCount: 0,
                ppEnabledLayerNames: ptr::null(),
                enabledExtensionCount: dev_exts.len() as u32,
                ppEnabledExtensionNames: if dev_exts.is_empty() { ptr::null() } else { dev_exts.as_ptr() },
                pEnabledFeatures: ptr::null(),
            };
            let mut dev: VkDevice = ptr::null_mut();
            let dr = create_dev(pd, &dci, ptr::null(), &mut dev);
            assert!(
                dr == 0 && !dev.is_null(),
                "Vulkan[{idx}] ({type_str}: {dev_name}): vkCreateDevice failed (VkResult={dr})"
            );

            let get_queue: unsafe extern "system" fn(VkDevice, u32, u32, *mut VkQueue) =
                std::mem::transmute(gdpa(dev, c"vkGetDeviceQueue".as_ptr()));
            let wait_idle: unsafe extern "system" fn(VkDevice) -> VkResult =
                std::mem::transmute(gdpa(dev, c"vkDeviceWaitIdle".as_ptr()));
            let destroy_dev: unsafe extern "system" fn(VkDevice, *const c_void) =
                std::mem::transmute(gdpa(dev, c"vkDestroyDevice".as_ptr()));

            let mut queue: VkQueue = ptr::null_mut();
            get_queue(dev, qfam as u32, 0, &mut queue);
            assert!(!queue.is_null());

            let init = VulkanInit {
                struct_size: std::mem::size_of::<VulkanInit>() as u32,
                graphics_queue_family: qfam as u32,
                instance: inst as usize as u64,
                physical_device: pd as usize as u64,
                device: dev as usize as u64,
                graphics_queue: queue as usize as u64,
                get_instance_proc_addr: gipa_raw,
            };
            err.fill(0);
            let gpu = p2l_gpu_create_vulkan(&init, err.as_mut_ptr(), err.len());
            assert!(
                !gpu.is_null(),
                "Vulkan[{idx}] ({type_str}: {dev_name}): p2l_gpu_create_vulkan failed: {}",
                CStr::from_ptr(err.as_ptr()).to_string_lossy()
            );

            let label = format!("Vulkan[{idx}:{type_str}]");
            verify_gpu_device_conformance(gpu, BACKEND_VULKAN, &label, Some(5)); // SHADER_READ_ONLY_OPTIMAL
            p2l_gpu_destroy(gpu);

            let _ = wait_idle(dev);
            destroy_dev(dev, ptr::null());

            tested_total += 1;
            if props.deviceType == 1 || props.deviceType == 2 {
                tested_hw += 1;
            }
        }

        destroy_inst(inst, ptr::null());

        // 3. Standalone Vulkan creation + rapid lifecycle stress (3 iterations).
        if tested_total > 0 {
            for iter in 0..3 {
                err.fill(0);
                let gpu = p2l_gpu_create_vulkan(ptr::null(), err.as_mut_ptr(), err.len());
                assert!(
                    !gpu.is_null(),
                    "Standalone Vulkan iter {iter} failed: {}",
                    CStr::from_ptr(err.as_ptr()).to_string_lossy()
                );
                if iter == 0 {
                    verify_gpu_device_conformance(gpu, BACKEND_VULKAN, "Vulkan[Standalone]", None);
                }
                p2l_gpu_destroy(gpu);
            }
        }

        #[cfg(target_os = "windows")]
        { let _ = FreeLibrary(lib); }
        #[cfg(unix)]
        { let _ = dlclose(lib); }

        let min_hw = env_min("P2L_MIN_VULKAN_HW_GPUS");
        assert!(
            tested_hw >= min_hw,
            "Expected at least {min_hw} hardware Vulkan GPUs, tested {tested_hw} (total={tested_total})"
        );
        if env_flag("P2L_REQUIRE_VULKAN") {
            assert!(tested_total > 0, "P2L_REQUIRE_VULKAN=1 but no Vulkan devices passed");
        }
    }
}

// =============================================================================
// 3. Windows Direct3D 12 & Direct3D 11: Enumerate & Test EVERY DXGI Adapter + WARP
// =============================================================================

#[cfg(all(
    target_os = "windows",
    feature = "gpu-software",
    any(feature = "gpu-d3d12", feature = "gpu-d3d11")
))]
mod win_dxgi {
    use super::*;

    pub type HRESULT = i32;

    #[repr(C)]
    #[derive(Clone, Copy)]
    pub struct GUID {
        pub d1: u32,
        pub d2: u16,
        pub d3: u16,
        pub d4: [u8; 8],
    }

    pub const IID_IDXGIFACTORY1: GUID = GUID {
        d1: 0x770a_ae78,
        d2: 0xf26f,
        d3: 0x4dba,
        d4: [0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87],
    };
    pub const IID_ID3D12_DEVICE: GUID = GUID {
        d1: 0x1898_19f1,
        d2: 0x1db6,
        d3: 0x4b57,
        d4: [0xbe, 0x54, 0x18, 0x21, 0x33, 0x9b, 0x85, 0xf7],
    };
    pub const IID_ID3D12_COMMAND_QUEUE: GUID = GUID {
        d1: 0x0ec8_70a6,
        d2: 0x5d7e,
        d3: 0x4c22,
        d4: [0x8c, 0xfc, 0x5b, 0xaa, 0xe0, 0x76, 0x16, 0xed],
    };

    #[repr(C)]
    pub struct DXGI_ADAPTER_DESC1 {
        pub Description: [u16; 128],
        pub VendorId: u32,
        pub DeviceId: u32,
        pub SubSysId: u32,
        pub Revision: u32,
        pub DedicatedVideoMemory: usize,
        pub DedicatedSystemMemory: usize,
        pub SharedSystemMemory: usize,
        pub AdapterLuid: [u32; 2],
        pub Flags: u32,
    }

    #[link(name = "dxgi", kind = "dylib")]
    extern "system" {
        pub fn CreateDXGIFactory1(riid: *const GUID, ppFactory: *mut *mut c_void) -> HRESULT;
    }

    #[inline]
    pub unsafe fn vtable_slot(com_ptr: *mut c_void, index: usize) -> *const c_void {
        let vtbl = *(com_ptr as *const *const *const c_void);
        *vtbl.add(index)
    }

    #[inline]
    pub unsafe fn com_release(com_ptr: *mut c_void) {
        if !com_ptr.is_null() {
            let f: unsafe extern "system" fn(*mut c_void) -> u32 =
                std::mem::transmute(vtable_slot(com_ptr, 2));
            f(com_ptr);
        }
    }

    pub unsafe fn enumerate_dxgi_adapters() -> Vec<(*mut c_void, String, bool)> {
        let mut factory: *mut c_void = ptr::null_mut();
        if CreateDXGIFactory1(&IID_IDXGIFACTORY1, &mut factory) < 0 || factory.is_null() {
            return Vec::new();
        }
        // IDXGIFactory1::EnumAdapters1 is vtable slot 12
        let enum_adapters1: unsafe extern "system" fn(*mut c_void, u32, *mut *mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(factory, 12));
        let mut out = Vec::new();
        let mut idx = 0u32;
        loop {
            let mut adapter: *mut c_void = ptr::null_mut();
            let hr = enum_adapters1(factory, idx, &mut adapter);
            if hr < 0 || adapter.is_null() {
                break;
            }
            // IDXGIAdapter1::GetDesc1 is vtable slot 10
            let get_desc1: unsafe extern "system" fn(*mut c_void, *mut DXGI_ADAPTER_DESC1) -> HRESULT =
                std::mem::transmute(vtable_slot(adapter, 10));
            let mut desc: DXGI_ADAPTER_DESC1 = std::mem::zeroed();
            let name = if get_desc1(adapter, &mut desc) >= 0 {
                let len = desc.Description.iter().position(|&c| c == 0).unwrap_or(128);
                String::from_utf16_lossy(&desc.Description[..len])
            } else {
                format!("DXGI Adapter #{idx}")
            };
            let is_software = (desc.Flags & 2) != 0; // DXGI_ADAPTER_FLAG_SOFTWARE
            out.push((adapter, name, is_software));
            idx += 1;
        }
        com_release(factory);
        out
    }
}

#[cfg(all(target_os = "windows", feature = "gpu-software", feature = "gpu-d3d12"))]
#[test]
fn all_d3d12_adapters_and_warp_conformance() {
    #[repr(C)]
    struct D3D12_COMMAND_QUEUE_DESC {
        Type: u32,
        Priority: i32,
        Flags: u32,
        NodeMask: u32,
    }
    #[link(name = "d3d12", kind = "dylib")]
    extern "system" {
        fn D3D12CreateDevice(
            pAdapter: *mut c_void,
            MinimumFeatureLevel: u32,
            riid: *const win_dxgi::GUID,
            ppDevice: *mut *mut c_void,
        ) -> win_dxgi::HRESULT;
    }

    unsafe {
        let adapters = win_dxgi::enumerate_dxgi_adapters();
        let mut tested_hw = 0usize;
        let mut tested_warp = 0usize;
        let mut err = [0 as c_char; 256];

        for (idx, (adapter, name, is_sw)) in adapters.into_iter().enumerate() {
            let kind = if is_sw { "WARP" } else { "HW" };
            let mut device: *mut c_void = ptr::null_mut();
            let hr = D3D12CreateDevice(adapter, 0xb000, &win_dxgi::IID_ID3D12_DEVICE, &mut device);
            win_dxgi::com_release(adapter);
            if hr < 0 || device.is_null() {
                eprintln!("[INFO] D3D12[{idx}:{kind}] \"{name}\" skipped (D3D12CreateDevice hr=0x{:08x})", hr as u32);
                continue;
            }
            let create_queue: unsafe extern "system" fn(
                *mut c_void,
                *const D3D12_COMMAND_QUEUE_DESC,
                *const win_dxgi::GUID,
                *mut *mut c_void,
            ) -> win_dxgi::HRESULT = std::mem::transmute(win_dxgi::vtable_slot(device, 8));
            let qd = D3D12_COMMAND_QUEUE_DESC { Type: 0, Priority: 0, Flags: 0, NodeMask: 0 };
            let mut queue: *mut c_void = ptr::null_mut();
            assert!(
                create_queue(device, &qd, &win_dxgi::IID_ID3D12_COMMAND_QUEUE, &mut queue) >= 0
                    && !queue.is_null(),
                "D3D12[{idx}:{kind}] \"{name}\": CreateCommandQueue failed"
            );

            err.fill(0);
            let gpu = p2l_gpu_create_d3d12(device as u64, queue as u64, err.as_mut_ptr(), err.len());
            assert!(
                !gpu.is_null(),
                "D3D12[{idx}:{kind}] \"{name}\": p2l_gpu_create_d3d12 failed: {}",
                CStr::from_ptr(err.as_ptr()).to_string_lossy()
            );

            let label = format!("D3D12[{idx}:{kind}]");
            // Simulate Skia COPY_SOURCE (0x800) handoff between frames
            verify_gpu_device_conformance(gpu, BACKEND_D3D12, &label, Some(0x800));
            p2l_gpu_destroy(gpu);
            win_dxgi::com_release(queue);
            win_dxgi::com_release(device);

            if is_sw {
                tested_warp += 1;
            } else {
                tested_hw += 1;
            }
        }

        let min_hw = env_min("P2L_MIN_D3D12_HW_ADAPTERS");
        assert!(
            tested_hw >= min_hw,
            "Expected at least {min_hw} hardware D3D12 adapters, tested {tested_hw} (warp={tested_warp})"
        );
        assert!(
            tested_hw + tested_warp > 0,
            "At least one D3D12 adapter (hardware or WARP) must pass on Windows"
        );
    }
}

#[cfg(all(target_os = "windows", feature = "gpu-software", feature = "gpu-d3d11"))]
#[test]
fn all_d3d11_adapters_and_warp_conformance() {
    #[link(name = "kernel32", kind = "dylib")]
    extern "system" {
        fn LoadLibraryExA(name: *const c_char, hfile: *mut c_void, flags: u32) -> *mut c_void;
        fn GetProcAddress(hmod: *mut c_void, name: *const c_char) -> *mut c_void;
        fn FreeLibrary(hmod: *mut c_void) -> i32;
    }

    type D3D11CreateDeviceFn = unsafe extern "system" fn(
        *mut c_void,
        u32,
        *mut c_void,
        u32,
        *const u32,
        u32,
        u32,
        *mut *mut c_void,
        *mut u32,
        *mut *mut c_void,
    ) -> win_dxgi::HRESULT;

    unsafe {
        let d3d11 = LoadLibraryExA(c"d3d11.dll".as_ptr(), ptr::null_mut(), 0x0000_0800);
        assert!(!d3d11.is_null(), "Failed to load d3d11.dll");
        let proc = GetProcAddress(d3d11, c"D3D11CreateDevice".as_ptr());
        assert!(!proc.is_null());
        let create_dev: D3D11CreateDeviceFn = std::mem::transmute(proc);

        let adapters = win_dxgi::enumerate_dxgi_adapters();
        let mut tested_hw = 0usize;
        let mut tested_warp = 0usize;
        let mut err = [0 as c_char; 256];
        let fl = [0xb000u32]; // D3D_FEATURE_LEVEL_11_0

        for (idx, (adapter, name, is_sw)) in adapters.into_iter().enumerate() {
            let kind = if is_sw { "WARP" } else { "HW" };
            let mut device: *mut c_void = ptr::null_mut();
            let mut context: *mut c_void = ptr::null_mut();
            let mut actual_fl = 0u32;
            // D3D_DRIVER_TYPE_UNKNOWN (0) is required when passing a non-null IDXGIAdapter*.
            let hr = create_dev(
                adapter,
                0,
                ptr::null_mut(),
                0x20, // D3D11_CREATE_DEVICE_BGRA_SUPPORT
                fl.as_ptr(),
                1,
                7, // D3D11_SDK_VERSION
                &mut device,
                &mut actual_fl,
                &mut context,
            );
            win_dxgi::com_release(adapter);
            if hr < 0 || device.is_null() || context.is_null() {
                win_dxgi::com_release(context);
                win_dxgi::com_release(device);
                eprintln!("[INFO] D3D11[{idx}:{kind}] \"{name}\" skipped (hr=0x{:08x})", hr as u32);
                continue;
            }

            err.fill(0);
            let gpu = p2l_gpu_create_d3d11(device as u64, context as u64, err.as_mut_ptr(), err.len());
            assert!(
                !gpu.is_null(),
                "D3D11[{idx}:{kind}] \"{name}\": p2l_gpu_create_d3d11 failed: {}",
                CStr::from_ptr(err.as_ptr()).to_string_lossy()
            );

            let label = format!("D3D11[{idx}:{kind}]");
            verify_gpu_device_conformance(gpu, BACKEND_D3D11, &label, None);
            p2l_gpu_destroy(gpu);
            win_dxgi::com_release(context);
            win_dxgi::com_release(device);

            if is_sw {
                tested_warp += 1;
            } else {
                tested_hw += 1;
            }
        }

        let _ = FreeLibrary(d3d11);

        let min_hw = env_min("P2L_MIN_D3D11_HW_ADAPTERS");
        assert!(
            tested_hw >= min_hw,
            "Expected at least {min_hw} hardware D3D11 adapters, tested {tested_hw} (warp={tested_warp})"
        );
        assert!(
            tested_hw + tested_warp > 0,
            "At least one D3D11 adapter (hardware or WARP) must pass on Windows"
        );
    }
}

// =============================================================================
// 4. Windows OpenGL (WGL 3.3 Core)
// =============================================================================

#[cfg(all(target_os = "windows", feature = "gpu-software", feature = "gpu-opengl"))]
#[test]
fn windows_opengl_wgl_conformance() {
    let _turn = driver_turn::DriverTurn::take();

    #[repr(C)]
    struct PIXELFORMATDESCRIPTOR {
        nSize: u16,
        nVersion: u16,
        dwFlags: u32,
        iPixelType: u8,
        cColorBits: u8,
        cRedBits: u8,
        cRedShift: u8,
        cGreenBits: u8,
        cGreenShift: u8,
        cBlueBits: u8,
        cBlueShift: u8,
        cAlphaBits: u8,
        cAlphaShift: u8,
        cAccumBits: u8,
        cAccumRedBits: u8,
        cAccumGreenBits: u8,
        cAccumBlueBits: u8,
        cAccumAlphaBits: u8,
        cDepthBits: u8,
        cStencilBits: u8,
        cAuxBuffers: u8,
        iLayerType: u8,
        bReserved: u8,
        dwLayerMask: u32,
        dwVisibleMask: u32,
        dwDamageMask: u32,
    }

    #[link(name = "user32", kind = "dylib")]
    extern "system" {
        fn CreateWindowExA(
            dwExStyle: u32,
            lpClassName: *const c_char,
            lpWindowName: *const c_char,
            dwStyle: u32,
            X: i32,
            Y: i32,
            nWidth: i32,
            nHeight: i32,
            hWndParent: *mut c_void,
            hMenu: *mut c_void,
            hInstance: *mut c_void,
            lpParam: *mut c_void,
        ) -> *mut c_void;
        fn GetDC(hWnd: *mut c_void) -> *mut c_void;
        fn ReleaseDC(hWnd: *mut c_void, hDC: *mut c_void) -> i32;
        fn DestroyWindow(hWnd: *mut c_void) -> i32;
    }
    #[link(name = "gdi32", kind = "dylib")]
    extern "system" {
        fn ChoosePixelFormat(hdc: *mut c_void, ppfd: *const PIXELFORMATDESCRIPTOR) -> i32;
        fn SetPixelFormat(hdc: *mut c_void, format: i32, ppfd: *const PIXELFORMATDESCRIPTOR) -> i32;
    }
    #[link(name = "opengl32", kind = "dylib")]
    extern "system" {
        fn wglCreateContext(hdc: *mut c_void) -> *mut c_void;
        fn wglDeleteContext(hglrc: *mut c_void) -> i32;
        fn wglMakeCurrent(hdc: *mut c_void, hglrc: *mut c_void) -> i32;
        fn wglGetProcAddress(name: *const c_char) -> *const c_void;
    }

    unsafe {
        let hwnd = CreateWindowExA(
            0,
            c"STATIC".as_ptr(),
            c"p2l_wgl_conformance".as_ptr(),
            0x8000_0000,
            0,
            0,
            64,
            64,
            ptr::null_mut(),
            ptr::null_mut(),
            ptr::null_mut(),
            ptr::null_mut(),
        );
        if hwnd.is_null() {
            assert!(!env_flag("P2L_REQUIRE_OPENGL"), "CreateWindowExA failed");
            return;
        }
        let hdc = GetDC(hwnd);
        let mut pfd: PIXELFORMATDESCRIPTOR = std::mem::zeroed();
        pfd.nSize = std::mem::size_of::<PIXELFORMATDESCRIPTOR>() as u16;
        pfd.nVersion = 1;
        pfd.dwFlags = 0x25; // PFD_DRAW_TO_WINDOW | PFD_SUPPORT_OPENGL | PFD_DOUBLEBUFFER
        pfd.cColorBits = 32;
        pfd.cAlphaBits = 8;
        pfd.cDepthBits = 24;
        pfd.cStencilBits = 8;
        let pf = ChoosePixelFormat(hdc, &pfd);
        if pf == 0 || SetPixelFormat(hdc, pf, &pfd) == 0 {
            ReleaseDC(hwnd, hdc);
            DestroyWindow(hwnd);
            assert!(!env_flag("P2L_REQUIRE_OPENGL"), "SetPixelFormat failed");
            return;
        }
        let legacy = wglCreateContext(hdc);
        if legacy.is_null() || wglMakeCurrent(hdc, legacy) == 0 {
            if !legacy.is_null() {
                wglDeleteContext(legacy);
            }
            ReleaseDC(hwnd, hdc);
            DestroyWindow(hwnd);
            assert!(!env_flag("P2L_REQUIRE_OPENGL"), "wglCreateContext failed");
            return;
        }

        // Upgrade to OpenGL 3.3 Core when WGL_ARB_create_context is available.
        let mut active_ctx = legacy;
        let create_attribs_raw = wglGetProcAddress(c"wglCreateContextAttribsARB".as_ptr());
        if !create_attribs_raw.is_null() {
            type WglCreateAttribs =
                unsafe extern "system" fn(*mut c_void, *mut c_void, *const i32) -> *mut c_void;
            let create_attribs: WglCreateAttribs = std::mem::transmute(create_attribs_raw);
            let attribs = [
                0x2091, 3, // WGL_CONTEXT_MAJOR_VERSION_ARB
                0x2092, 3, // WGL_CONTEXT_MINOR_VERSION_ARB
                0x9126, 1, // WGL_CONTEXT_PROFILE_MASK_ARB = CORE
                0,
            ];
            let core = create_attribs(hdc, ptr::null_mut(), attribs.as_ptr());
            if !core.is_null() && wglMakeCurrent(hdc, core) != 0 {
                wglDeleteContext(legacy);
                active_ctx = core;
            } else if !core.is_null() {
                wglDeleteContext(core);
            }
        }

        let mut err = [0 as c_char; 256];
        let gpu = p2l_gpu_create_opengl_current(false, err.as_mut_ptr(), err.len());
        if gpu.is_null() {
            let msg = CStr::from_ptr(err.as_ptr()).to_string_lossy().into_owned();
            wglMakeCurrent(ptr::null_mut(), ptr::null_mut());
            wglDeleteContext(active_ctx);
            ReleaseDC(hwnd, hdc);
            DestroyWindow(hwnd);
            assert!(!env_flag("P2L_REQUIRE_OPENGL"), "WGL OpenGL 3.3 init failed: {msg}");
            eprintln!("[SKIP] WGL OpenGL 3.3 unavailable: {msg}");
            return;
        }

        verify_gpu_device_conformance(gpu, BACKEND_OPENGL, "OpenGL[WGL]", None);
        p2l_gpu_destroy(gpu);

        wglMakeCurrent(ptr::null_mut(), ptr::null_mut());
        wglDeleteContext(active_ctx);
        ReleaseDC(hwnd, hdc);
        DestroyWindow(hwnd);
    }
}

// =============================================================================
// 5. Linux / Android Headless EGL (Desktop GL 3.3+ Core + GLES 3.0+)
// =============================================================================

#[cfg(all(
    any(target_os = "linux", target_os = "android"),
    feature = "gpu-software",
    feature = "gpu-opengl"
))]
#[test]
fn linux_opengl_egl_and_glx_conformance() {
    let _turn = driver_turn::DriverTurn::take();
    #[link(name = "dl")]
    extern "C" {
        fn dlopen(filename: *const c_char, flags: i32) -> *mut c_void;
        fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
        fn dlclose(handle: *mut c_void) -> i32;
    }

    type EGLDisplay = *mut c_void;
    type EGLConfig = *mut c_void;
    type EGLContext = *mut c_void;
    type EGLSurface = *mut c_void;

    const EGL_PLATFORM_SURFACELESS_MESA: u32 = 0x31DD;
    const EGL_SURFACE_TYPE: i32 = 0x3033;
    const EGL_PBUFFER_BIT: i32 = 0x0001;
    const EGL_RENDERABLE_TYPE: i32 = 0x3040;
    const EGL_OPENGL_BIT: i32 = 0x0008;
    const EGL_OPENGL_ES3_BIT: i32 = 0x0040;
    const EGL_WIDTH: i32 = 0x3057;
    const EGL_HEIGHT: i32 = 0x3056;
    const EGL_RED_SIZE: i32 = 0x3024;
    const EGL_GREEN_SIZE: i32 = 0x3023;
    const EGL_BLUE_SIZE: i32 = 0x3022;
    const EGL_ALPHA_SIZE: i32 = 0x3021;
    const EGL_NONE: i32 = 0x3038;
    const EGL_OPENGL_API: u32 = 0x30A2;
    const EGL_OPENGL_ES_API: u32 = 0x30A0;
    const EGL_CONTEXT_MAJOR_VERSION: i32 = 0x3098;
    const EGL_CONTEXT_MINOR_VERSION: i32 = 0x30FB;
    const EGL_CONTEXT_OPENGL_PROFILE_MASK: i32 = 0x30FD;
    const EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT: i32 = 0x00000001;

    unsafe {
        let mut tested = 0usize;

        #[cfg(all(target_os = "android", target_pointer_width = "32"))]
        const RTLD_NOW: i32 = 0;
        #[cfg(not(all(target_os = "android", target_pointer_width = "32")))]
        const RTLD_NOW: i32 = 2;

        let mut egl_lib: *mut c_void = ptr::null_mut();
        for name in [c"libEGL.so.1", c"libEGL.so"] {
            egl_lib = dlopen(name.as_ptr(), RTLD_NOW);
            if !egl_lib.is_null() {
                break;
            }
        }
        if !egl_lib.is_null() {
            let get_display: unsafe extern "C" fn(*mut c_void) -> EGLDisplay =
                std::mem::transmute(dlsym(egl_lib, c"eglGetDisplay".as_ptr()));
            let get_platform_display_raw = dlsym(egl_lib, c"eglGetPlatformDisplay".as_ptr());
            let initialize: unsafe extern "C" fn(EGLDisplay, *mut i32, *mut i32) -> u32 =
                std::mem::transmute(dlsym(egl_lib, c"eglInitialize".as_ptr()));
            let terminate: unsafe extern "C" fn(EGLDisplay) -> u32 =
                std::mem::transmute(dlsym(egl_lib, c"eglTerminate".as_ptr()));
            let choose_config: unsafe extern "C" fn(EGLDisplay, *const i32, *mut EGLConfig, i32, *mut i32) -> u32 =
                std::mem::transmute(dlsym(egl_lib, c"eglChooseConfig".as_ptr()));
            let bind_api: unsafe extern "C" fn(u32) -> u32 =
                std::mem::transmute(dlsym(egl_lib, c"eglBindAPI".as_ptr()));
            let create_context: unsafe extern "C" fn(EGLDisplay, EGLConfig, EGLContext, *const i32) -> EGLContext =
                std::mem::transmute(dlsym(egl_lib, c"eglCreateContext".as_ptr()));
            let destroy_context: unsafe extern "C" fn(EGLDisplay, EGLContext) -> u32 =
                std::mem::transmute(dlsym(egl_lib, c"eglDestroyContext".as_ptr()));
            let create_pbuffer: unsafe extern "C" fn(EGLDisplay, EGLConfig, *const i32) -> EGLSurface =
                std::mem::transmute(dlsym(egl_lib, c"eglCreatePbufferSurface".as_ptr()));
            let destroy_surface: unsafe extern "C" fn(EGLDisplay, EGLSurface) -> u32 =
                std::mem::transmute(dlsym(egl_lib, c"eglDestroySurface".as_ptr()));
            let make_current: unsafe extern "C" fn(EGLDisplay, EGLSurface, EGLSurface, EGLContext) -> u32 =
                std::mem::transmute(dlsym(egl_lib, c"eglMakeCurrent".as_ptr()));

            // Try surfaceless EGL display first on desktop Linux, then default display.
            let mut dpy: EGLDisplay = ptr::null_mut();
            #[cfg(target_os = "linux")]
            if !get_platform_display_raw.is_null() {
                let get_plat: unsafe extern "C" fn(u32, *mut c_void, *const isize) -> EGLDisplay =
                    std::mem::transmute(get_platform_display_raw);
                dpy = get_plat(EGL_PLATFORM_SURFACELESS_MESA, ptr::null_mut(), ptr::null());
            }
            #[cfg(not(target_os = "linux"))]
            let _ = (get_platform_display_raw, EGL_PLATFORM_SURFACELESS_MESA, EGL_OPENGL_BIT, EGL_OPENGL_API, EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT);
            if dpy.is_null() {
                dpy = get_display(ptr::null_mut());
            }

            let mut maj = 0i32;
            let mut min = 0i32;
            if !dpy.is_null() && initialize(dpy, &mut maj, &mut min) != 0 {
                // Keep libGL/libGLES loaded so `p2l_gpu_create_opengl_current` resolves core symbols.
                let mut gl_lib: *mut c_void = ptr::null_mut();
                #[cfg(target_os = "linux")]
                {
                    gl_lib = dlopen(c"libOpenGL.so.0".as_ptr(), 1 | 256);
                }
                let mut gles_lib: *mut c_void = ptr::null_mut();
                for name in [c"libGLESv3.so", c"libGLESv2.so.2", c"libGLESv2.so"] {
                    gles_lib = dlopen(name.as_ptr(), 1 | 256);
                    if !gles_lib.is_null() {
                        break;
                    }
                }

                // A. EGL Desktop OpenGL 3.3 Core (Linux)
                #[cfg(target_os = "linux")]
                if bind_api(EGL_OPENGL_API) != 0 {
                    let cfg_attribs = [
                        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                        EGL_RENDERABLE_TYPE, EGL_OPENGL_BIT,
                        EGL_NONE,
                    ];
                    let mut cfg: EGLConfig = ptr::null_mut();
                    let mut num = 0i32;
                    let has_cfg = choose_config(dpy, cfg_attribs.as_ptr(), &mut cfg, 1, &mut num) != 0 && num > 0;
                    let ctx_attribs = [
                        EGL_CONTEXT_MAJOR_VERSION, 3,
                        EGL_CONTEXT_MINOR_VERSION, 3,
                        EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT,
                        EGL_NONE,
                    ];
                    let mut ctx = if has_cfg {
                        create_context(dpy, cfg, ptr::null_mut(), ctx_attribs.as_ptr())
                    } else {
                        ptr::null_mut()
                    };
                    if ctx.is_null() {
                        ctx = create_context(dpy, ptr::null_mut(), ptr::null_mut(), ctx_attribs.as_ptr());
                    }
                    if !ctx.is_null() && make_current(dpy, ptr::null_mut(), ptr::null_mut(), ctx) != 0 {
                        let mut err = [0 as c_char; 256];
                        let gpu = p2l_gpu_create_opengl_current(false, err.as_mut_ptr(), err.len());
                        assert!(
                            !gpu.is_null(),
                            "Linux EGL Desktop GL 3.3 Core init failed: {}",
                            CStr::from_ptr(err.as_ptr()).to_string_lossy()
                        );
                        verify_gpu_device_conformance(gpu, BACKEND_OPENGL, "OpenGL[Linux-EGL-DesktopCore]", None);
                        p2l_gpu_destroy(gpu);
                        tested += 1;
                        make_current(dpy, ptr::null_mut(), ptr::null_mut(), ptr::null_mut());
                    }
                    if !ctx.is_null() {
                        destroy_context(dpy, ctx);
                    }
                }

                // B. EGL OpenGL ES 3.0+ (Linux + Android)
                if bind_api(EGL_OPENGL_ES_API) != 0 {
                    let cfg_attribs = [
                        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                        EGL_RED_SIZE, 8,
                        EGL_GREEN_SIZE, 8,
                        EGL_BLUE_SIZE, 8,
                        EGL_ALPHA_SIZE, 8,
                        EGL_NONE,
                    ];
                    let mut cfg: EGLConfig = ptr::null_mut();
                    let mut num = 0i32;
                    let has_cfg = choose_config(dpy, cfg_attribs.as_ptr(), &mut cfg, 1, &mut num) != 0 && num > 0;
                    let ctx_attribs = [
                        EGL_CONTEXT_MAJOR_VERSION, 3,
                        EGL_CONTEXT_MINOR_VERSION, 0,
                        EGL_NONE,
                    ];
                    let mut ctx = if has_cfg {
                        create_context(dpy, cfg, ptr::null_mut(), ctx_attribs.as_ptr())
                    } else {
                        ptr::null_mut()
                    };
                    if ctx.is_null() {
                        ctx = create_context(dpy, ptr::null_mut(), ptr::null_mut(), ctx_attribs.as_ptr());
                    }
                    let mut surf: EGLSurface = ptr::null_mut();
                    let mut is_current = !ctx.is_null()
                        && make_current(dpy, ptr::null_mut(), ptr::null_mut(), ctx) != 0;
                    if !is_current && !ctx.is_null() && has_cfg {
                        let pb_attribs = [EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE];
                        surf = create_pbuffer(dpy, cfg, pb_attribs.as_ptr());
                        if !surf.is_null() {
                            is_current = make_current(dpy, surf, surf, ctx) != 0;
                        }
                    }
                    if is_current {
                        let mut err = [0 as c_char; 256];
                        let gpu = p2l_gpu_create_opengl_current(true, err.as_mut_ptr(), err.len());
                        assert!(
                            !gpu.is_null(),
                            "EGL GLES 3.0 init failed: {}",
                            CStr::from_ptr(err.as_ptr()).to_string_lossy()
                        );
                        let label = if cfg!(target_os = "android") {
                            "OpenGL[Android-EGL-GLES3]"
                        } else {
                            "OpenGL[Linux-EGL-GLES3]"
                        };
                        verify_gpu_device_conformance(gpu, BACKEND_OPENGL, label, None);
                        p2l_gpu_destroy(gpu);
                        tested += 1;
                        make_current(dpy, ptr::null_mut(), ptr::null_mut(), ptr::null_mut());
                    }
                    if !surf.is_null() {
                        destroy_surface(dpy, surf);
                    }
                    if !ctx.is_null() {
                        destroy_context(dpy, ctx);
                    }
                }

                terminate(dpy);
                if !gles_lib.is_null() { dlclose(gles_lib); }
                if !gl_lib.is_null() { dlclose(gl_lib); }
            }
            dlclose(egl_lib);
        }

        if env_flag("P2L_REQUIRE_OPENGL") {
            assert!(tested > 0, "P2L_REQUIRE_OPENGL=1 but no EGL/GLES context passed");
        }
    }
}

// =============================================================================
// 6. macOS Metal: Enumerate & Test EVERY Metal Device (Apple Silicon + Intel / Discrete)
// =============================================================================

#[cfg(all(target_os = "macos", feature = "gpu-software", feature = "gpu-metal"))]
#[test]
fn macos_all_metal_devices_conformance() {
    let _turn = driver_turn::DriverTurn::take();
    type Id = *mut c_void;
    type Sel = *mut c_void;

    #[link(name = "Metal", kind = "framework")]
    extern "C" {
        fn MTLCopyAllDevices() -> Id;
        fn MTLCreateSystemDefaultDevice() -> Id;
    }
    #[link(name = "objc", kind = "dylib")]
    extern "C" {
        fn sel_registerName(name: *const c_char) -> Sel;
        fn objc_msgSend();
        fn objc_autoreleasePoolPush() -> *mut c_void;
        fn objc_autoreleasePoolPop(pool: *mut c_void);
    }

    unsafe {
        let pool = objc_autoreleasePoolPush();
        let get_count: unsafe extern "C" fn(Id, Sel) -> usize = std::mem::transmute(objc_msgSend as *const ());
        let obj_at: unsafe extern "C" fn(Id, Sel, usize) -> Id = std::mem::transmute(objc_msgSend as *const ());
        let get_id: unsafe extern "C" fn(Id, Sel) -> Id = std::mem::transmute(objc_msgSend as *const ());
        let release: unsafe extern "C" fn(Id, Sel) = std::mem::transmute(objc_msgSend as *const ());

        let mut devices: Vec<(Id, bool)> = Vec::new();
        let arr = MTLCopyAllDevices();
        if !arr.is_null() {
            let n = get_count(arr, sel_registerName(c"count".as_ptr()));
            for i in 0..n {
                let d = obj_at(arr, sel_registerName(c"objectAtIndex:".as_ptr()), i);
                if !d.is_null() {
                    devices.push((d, false));
                }
            }
        }
        if devices.is_empty() {
            let def = MTLCreateSystemDefaultDevice();
            if !def.is_null() {
                devices.push((def, true));
            }
        }

        let mut tested = 0usize;
        let mut err = [0 as c_char; 256];
        for (idx, (dev, owned)) in devices.into_iter().enumerate() {
            let queue = get_id(dev, sel_registerName(c"newCommandQueue".as_ptr()));
            if queue.is_null() {
                if owned {
                    release(dev, sel_registerName(c"release".as_ptr()));
                }
                continue;
            }
            err.fill(0);
            let gpu = p2l_gpu_create_metal(dev as u64, queue as u64, err.as_mut_ptr(), err.len());
            assert!(
                !gpu.is_null(),
                "Metal[{idx}]: p2l_gpu_create_metal failed: {}",
                CStr::from_ptr(err.as_ptr()).to_string_lossy()
            );
            let label = format!("Metal[{idx}]");
            verify_gpu_device_conformance(gpu, BACKEND_METAL, &label, None);
            p2l_gpu_destroy(gpu);
            tested += 1;

            release(queue, sel_registerName(c"release".as_ptr()));
            if owned {
                release(dev, sel_registerName(c"release".as_ptr()));
            }
        }
        if !arr.is_null() {
            release(arr, sel_registerName(c"release".as_ptr()));
        }
        objc_autoreleasePoolPop(pool);

        if env_flag("P2L_REQUIRE_METAL") {
            assert!(tested > 0, "P2L_REQUIRE_METAL=1 but no Metal devices passed");
        }
    }
}
