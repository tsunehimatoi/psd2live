//! Native Windows Direct3D 12 `GpuBackend` (`P2L_GPU_BACKEND_D3D12`), sharing the host's
//! `ID3D12Device*` and `ID3D12CommandQueue*` on both `x86_64` and `aarch64` Windows with zero
//! external crate dependencies and automatic `D3D12_RESOURCE_STATE_COMMON` handoff.

#![allow(non_snake_case, non_camel_case_types, clippy::too_many_arguments)]

mod render;
mod resources;
mod sys;

use self::sys::*;
use std::collections::{HashMap, VecDeque};
use std::ffi::{c_void, CString};
use std::ptr;

struct D3dTextureEntry {
    resource: *mut c_void,
    srv_slot: u32,
    width: u32,
    height: u32,
    mipmapped: bool,
    filtering: i32,
}

const MESH_SLAB_PAGE_BYTES: usize = 4 * 1024 * 1024;
const MESH_MIN_BUCKET_SHIFT: u32 = 6; // 64 B
const MESH_MAX_BUCKET_SHIFT: u32 = 20; // 1 MiB
const MESH_BUCKET_COUNT: usize = (MESH_MAX_BUCKET_SHIFT - MESH_MIN_BUCKET_SHIFT + 1) as usize;

struct MeshSlabPage {
    resource: *mut c_void,
    cpu_ptr: *mut u8,
    gpu_va: u64,
    cap: usize,
    used: usize,
}

#[derive(Clone, Copy, Default)]
enum MeshAlloc {
    #[default]
    None,
    Slab {
        bucket: u8,
        cpu_ptr: *mut u8,
        gpu_va: u64,
        cap: u32,
    },
    Dedicated {
        resource: *mut c_void,
        cpu_ptr: *mut u8,
        gpu_va: u64,
        cap: u32,
    },
}

impl MeshAlloc {
    #[inline]
    fn is_some(&self) -> bool {
        !matches!(self, MeshAlloc::None)
    }

    #[inline]
    fn gpu_va(&self) -> u64 {
        match *self {
            MeshAlloc::None => 0,
            MeshAlloc::Slab { gpu_va, .. } | MeshAlloc::Dedicated { gpu_va, .. } => gpu_va,
        }
    }

    #[inline]
    fn try_write_in_place(&self, bytes: &[u8]) -> bool {
        match *self {
            MeshAlloc::None => false,
            MeshAlloc::Slab { cpu_ptr, cap, .. } | MeshAlloc::Dedicated { cpu_ptr, cap, .. } => {
                if bytes.len() <= cap as usize {
                    if !bytes.is_empty() {
                        unsafe { ptr::copy_nonoverlapping(bytes.as_ptr(), cpu_ptr, bytes.len()) };
                    }
                    true
                } else {
                    false
                }
            }
        }
    }
}

#[derive(Default)]
struct D3dMesh {
    pos: MeshAlloc,
    pos_bytes: u32,
    uv: MeshAlloc,
    uv_bytes: u32,
    idx: MeshAlloc,
    idx_bytes: u32,
    idx_count: u32,
    last_draw_fence: u64,
}

struct D3dOffscreen {
    color_res: *mut c_void,
    color_state: u32,
    rtv_slot: u32,
    srv_slot: u32,
    ds_res: *mut c_void,
    dsv_slot: Option<u32>,
    width: u32,
    height: u32,
}

pub struct D3d12Target {
    capacity_width: u32,
    capacity_height: u32,
    effective_samples: u32,
    effective_scale: u32,
    resolve_res: *mut c_void,
    resolve_rtv_slot: Option<u32>,
    external_state: u32,
    msaa_res: *mut c_void,
    msaa_rtv_slot: Option<u32>,
    ssaa_res: *mut c_void,
    ssaa_rtv_slot: Option<u32>,
    ssaa_srv_slot: Option<u32>,
    ds_res: *mut c_void,
    dsv_slot: Option<u32>,
}

struct UploadPage {
    resource: *mut c_void,
    cpu_ptr: *mut u8,
    gpu_va: u64,
    cap: usize,
    used: usize,
    fence_val: u64,
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct PsoKey {
    program: u8,
    samples: u8,
    has_dsv: bool,
    blend: u8,      // 0=none, 1=source_over, 2=cubism_add, 3=cubism_mult
    cull: u8,       // 0=none, 1=back(CCW front), 2=front(CCW front)
    stencil: u8,    // 0=disabled, 1=write1, 2=test1, 3=invert_eo, 4=cover_eo, 5=once
    color_write: bool,
}

const MAX_CPU_SRVS: u32 = 32768;
const RING_SRV_COUNT: u32 = 65536;
const RING_USABLE_SRVS: u32 = (RING_SRV_COUNT / 3) * 3;
const MAX_RTVS: u32 = 512;
const MAX_DSVS: u32 = 256;
const MAX_FRAMES_IN_FLIGHT: usize = 3;

pub struct D3d12Backend {
    device: *mut c_void,
    queue: *mut c_void,
    adapter_name: CString,
    fence: *mut c_void,
    fence_event: *mut c_void,
    next_fence_val: u64,
    recording_cmd_list: bool,
    cmd_list: *mut c_void,
    allocators: Vec<(u64, *mut c_void)>,
    frame_fences: VecDeque<u64>,
    root_sig: *mut c_void,
    vs_mesh: Vec<u8>,
    ps_mesh: Vec<u8>,
    vs_full: Vec<u8>,
    ps_comp: Vec<u8>,
    ps_down: Vec<u8>,
    psos: HashMap<PsoKey, *mut c_void>,
    // Descriptor heaps
    cpu_srv_heap: *mut c_void,
    gpu_srv_heap: *mut c_void,
    sampler_heap: *mut c_void,
    rtv_heap: *mut c_void,
    dsv_heap: *mut c_void,
    srv_inc: usize,
    sampler_inc: usize,
    rtv_inc: usize,
    dsv_inc: usize,
    ring_srv_cursor: u32,
    current_cmd_srv_used: u32,
    ring_in_flight: VecDeque<(u64, u32)>,
    ring_in_flight_slots: u32,
    free_cpu_srvs: Vec<u32>,
    next_cpu_srv: u32,
    free_rtvs: Vec<u32>,
    next_rtv: u32,
    free_dsvs: Vec<u32>,
    next_dsv: u32,
    dummy_tex: *mut c_void,
    dummy_srv_slot: u32,
    next_tex_id: u32,
    textures: HashMap<u32, D3dTextureEntry>,
    meshes: HashMap<u32, D3dMesh>,
    mesh_slabs: Vec<MeshSlabPage>,
    free_mesh_buckets: [Vec<MeshAlloc>; MESH_BUCKET_COUNT],
    retired_mesh_allocs: Vec<(u64, MeshAlloc)>,
    layers: Vec<D3dOffscreen>,
    mask_offscreen: Option<D3dOffscreen>,
    snapshot_res: *mut c_void,
    snapshot_state: u32,
    snapshot_srv_slot: Option<u32>,
    snapshot_w: u32,
    snapshot_h: u32,
    upload_pages: Vec<UploadPage>,
    active_upload: Option<usize>,
    retired: Vec<(u64, *mut c_void)>,
    retired_cpu_srvs: Vec<(u64, u32)>,
    retired_rtvs: Vec<(u64, u32)>,
    retired_dsvs: Vec<(u64, u32)>,
}

impl Drop for D3d12Backend {
    fn drop(&mut self) {
        unsafe {
            self.wait_idle();
            for (_, res) in self.retired.drain(..) {
                com_release(res);
            }
            for (_, alloc) in self.retired_mesh_allocs.drain(..) {
                if let MeshAlloc::Dedicated { resource, .. } = alloc {
                    res_unmap(resource);
                    com_release(resource);
                }
            }
            for (_, m) in self.meshes.drain() {
                for alloc in [m.pos, m.uv, m.idx] {
                    if let MeshAlloc::Dedicated { resource, .. } = alloc {
                        res_unmap(resource);
                        com_release(resource);
                    }
                }
            }
            for slab in self.mesh_slabs.drain(..) {
                res_unmap(slab.resource);
                com_release(slab.resource);
            }
            for (_, t) in self.textures.drain() {
                com_release(t.resource);
            }
            for l in self.layers.drain(..) {
                com_release(l.color_res);
                com_release(l.ds_res);
            }
            if let Some(m) = self.mask_offscreen.take() {
                com_release(m.color_res);
                com_release(m.ds_res);
            }
            com_release(self.snapshot_res);
            com_release(self.dummy_tex);
            for p in self.upload_pages.drain(..) {
                res_unmap(p.resource);
                com_release(p.resource);
            }
            for (_, pso) in self.psos.drain() {
                com_release(pso);
            }
            com_release(self.root_sig);
            com_release(self.cmd_list);
            for (_, alloc) in self.allocators.drain(..) {
                com_release(alloc);
            }
            com_release(self.cpu_srv_heap);
            com_release(self.gpu_srv_heap);
            com_release(self.sampler_heap);
            com_release(self.rtv_heap);
            com_release(self.dsv_heap);
            com_release(self.fence);
            if !self.fence_event.is_null() {
                CloseHandle(self.fence_event);
            }
            com_release(self.queue);
            com_release(self.device);
        }
    }
}


#[cfg(all(test, feature = "gpu-software"))]
mod tests {
    use super::*;
    use crate::gpu::{
        software::SoftwareBackend, types::GpuBackend, GpuEngine, CMD_BEGIN_GROUP, CMD_DRAW_LEAF,
        CMD_END_GROUP, FILTER_NEAREST, FILTER_TRILINEAR, PIXEL_RGBA8_STRAIGHT,
    };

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
            riid: *const GUID,
            ppDevice: *mut *mut c_void,
        ) -> HRESULT;
    }

    unsafe fn create_hw_device_and_queue() -> Option<(*mut c_void, *mut c_void)> {
        let mut device: *mut c_void = ptr::null_mut();
        if D3D12CreateDevice(ptr::null_mut(), 0xb000, &IID_ID3D12_DEVICE, &mut device) < 0
            || device.is_null()
        {
            return None;
        }
        let create_queue: unsafe extern "system" fn(
            *mut c_void,
            *const D3D12_COMMAND_QUEUE_DESC,
            *const GUID,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 8));
        let qd = D3D12_COMMAND_QUEUE_DESC {
            Type: D3D12_COMMAND_LIST_TYPE_DIRECT,
            Priority: 0,
            Flags: 0,
            NodeMask: 0,
        };
        let mut queue: *mut c_void = ptr::null_mut();
        if create_queue(device, &qd, &IID_ID3D12_COMMAND_QUEUE, &mut queue) < 0 || queue.is_null() {
            com_release(device);
            return None;
        }
        Some((device, queue))
    }

    fn push_leaf(
        words: &mut Vec<u32>,
        mesh_id: u32,
        texture_id: u32,
        blend_mode: u32,
        opacity: f32,
        masks: &[(u32, u32)],
    ) {
        words.push(CMD_DRAW_LEAF);
        words.push(mesh_id);
        words.push(texture_id);
        words.push(blend_mode);
        words.push(0);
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
    fn d3d12_hardware_multi_frame_skia_handoff_msaa_ssaa_and_software_parity() {
        unsafe {
            let Some((device, queue)) = create_hw_device_and_queue() else {
                return;
            };
            let backend = D3d12Backend::new(device as u64, queue as u64)
                .expect("D3d12Backend::new must succeed without removing shared ID3D12Device");
            assert_eq!(backend.device_removed_reason(), 0);
            let mut d3d = GpuEngine::new(backend);
            let mut sw = GpuEngine::new(SoftwareBackend::new());

            // Upload 16x16 solid opaque red, 16x16 mipmapped blue, and 16x16 half-alpha mask.
            let mut red = vec![0u8; 16 * 16 * 4];
            let mut blue = vec![0u8; 16 * 16 * 4];
            let mut mask = vec![0u8; 16 * 16 * 4];
            for i in 0..(16 * 16) {
                red[i * 4] = 220;
                red[i * 4 + 1] = 40;
                red[i * 4 + 2] = 60;
                red[i * 4 + 3] = 255;
                blue[i * 4] = 40;
                blue[i * 4 + 1] = 120;
                blue[i * 4 + 2] = 240;
                blue[i * 4 + 3] = 255;
                let x = i % 16;
                let a = if x < 8 { 255 } else { 0 };
                mask[i * 4] = 255;
                mask[i * 4 + 1] = 255;
                mask[i * 4 + 2] = 255;
                mask[i * 4 + 3] = a;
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

            // Exercise sub-rect update_texture on red's top-left 4x4.
            let mut patch = vec![0u8; 4 * 4 * 4];
            for p in patch.chunks_exact_mut(4) {
                p.copy_from_slice(&[220, 40, 60, 255]);
            }
            assert!(d3d.update_texture(d3d_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
            assert!(sw.update_texture(sw_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));

            let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
            let idx = [0u32, 2, 1, 1, 2, 3];
            let full_pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
            assert!(d3d.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(d3d.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));

            let mut d3d_tgt = d3d.backend.create_target().unwrap();
            let mut sw_tgt = sw.backend.create_target().unwrap();

            // Run 96 consecutive un-waited frames with dynamic mesh deformation + Skia COPY_SOURCE state handoff
            // across single-sampled, 4x MSAA, 2x SSAA, and dynamic target resize.
            for frame in 0..96u32 {
                let (w, h, samples, scale) = match frame / 24 {
                    0 => (64, 64, 0, 1),
                    1 => (64, 64, 4, 1),
                    2 => (64, 64, 0, 2),
                    _ => (96, 80, 0, 1),
                };
                let dx = (frame % 8) as f32;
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
                let _ = sw.backend.ensure_target(&mut sw_tgt, w, h, 0, info.effective_scale);

                let mut cmds = Vec::new();
                push_leaf(&mut cmds, 1, d3d_red, 0, 1.0, &[]);
                cmds.push(CMD_BEGIN_GROUP);
                cmds.push(3); // Screen blend (isolated offscreen composite pass)
                cmds.push(0);
                cmds.push(0);
                cmds.push(0.85f32.to_bits());
                cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
                cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
                cmds.push(1);
                cmds.push(1);
                cmds.push(d3d_mask);
                push_leaf(&mut cmds, 2, d3d_blue, 0, 1.0, &[]);
                cmds.push(CMD_END_GROUP);

                assert!(d3d.draw_canvas_scene(
                    &mut d3d_tgt,
                    info.effective_scale,
                    w,
                    h,
                    [1.0, 0.0, 1.0, 0.0],
                    &cmds,
                ));
                assert_eq!(d3d.backend.device_removed_reason(), 0);

                // Simulate Skia wrapping `resolve_res` and transitioning it to COPY_SOURCE on makeImageSnapshot.
                d3d.backend
                    .notify_target_state(&mut d3d_tgt, D3D12_RESOURCE_STATE_COPY_SOURCE);

                if frame == 23 || frame == 95 {
                    let mut sw_cmds = Vec::new();
                    push_leaf(&mut sw_cmds, 1, sw_red, 0, 1.0, &[]);
                    sw_cmds.push(CMD_BEGIN_GROUP);
                    sw_cmds.push(3);
                    sw_cmds.push(0);
                    sw_cmds.push(0);
                    sw_cmds.push(0.85f32.to_bits());
                    sw_cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
                    sw_cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
                    sw_cmds.push(1);
                    sw_cmds.push(1);
                    sw_cmds.push(sw_mask);
                    push_leaf(&mut sw_cmds, 2, sw_blue, 0, 1.0, &[]);
                    sw_cmds.push(CMD_END_GROUP);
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

                    // Verify masked inside-left pixel (20, 20) and masked-out right pixel (44, 20) match software within 3 LSB.
                    for &(px, py) in &[(20usize, 20usize), (44, 20), (2, 2)] {
                        let off = (py * (w as usize) + px) * 4;
                        for c in 0..4 {
                            let diff = (d3d_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                            assert!(
                                diff <= 3,
                                "frame {frame} pixel ({px},{py}) ch {c} mismatch: d3d={} sw={}",
                                d3d_px[off + c],
                                sw_px[off + c]
                            );
                        }
                    }
                }
            }

            assert!(d3d.backend.mesh_slabs.len() <= 2, "Mesh slab sub-allocator should reuse slabs");
            d3d.backend.destroy_target(d3d_tgt);
            sw.backend.destroy_target(sw_tgt);
            assert_eq!(d3d.backend.device_removed_reason(), 0);
            drop(d3d);
            com_release(queue);
            com_release(device);
        }
    }

    #[test]
    fn d3d12_msaa_composite_layer_non_64_aligned_and_shrunk_viewport_never_removes_device() {
        unsafe {
            let Some((device, queue)) = create_hw_device_and_queue() else {
                return;
            };
            let backend = D3d12Backend::new(device as u64, queue as u64)
                .expect("D3d12Backend::new must succeed");
            let mut d3d = GpuEngine::new(backend);
            let mut sw = GpuEngine::new(SoftwareBackend::new());

            let mut red = vec![0u8; 8 * 8 * 4];
            let mut blue = vec![0u8; 8 * 8 * 4];
            for i in 0..(8 * 8) {
                red[i * 4..i * 4 + 4].copy_from_slice(&[200, 50, 70, 255]);
                blue[i * 4..i * 4 + 4].copy_from_slice(&[50, 140, 230, 255]);
            }
            let d3d_red = d3d.upload_texture(Some(&red), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR).unwrap();
            let d3d_blue = d3d.upload_texture(Some(&blue), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR).unwrap();
            let sw_red = sw.upload_texture(Some(&red), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR).unwrap();
            let sw_blue = sw.upload_texture(Some(&blue), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR).unwrap();

            let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
            let idx = [0u32, 2, 1, 1, 2, 3];
            // Oversized quad (-10..220) forces CompositeLayer scissor to clamp right at viewport edges.
            let pos = [-10.0f32, -10.0, 220.0, -10.0, -10.0, 220.0, 220.0, 220.0];
            assert!(d3d.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));

            let mut d3d_large = d3d.backend.create_target().unwrap();
            let mut d3d_small = d3d.backend.create_target().unwrap();
            let mut sw_small = sw.backend.create_target().unwrap();

            // Step 1: Grow shared `snapshot_res` to non-64-multiple 190 x 150.
            let _ = d3d.backend.ensure_target(&mut d3d_large, 190, 150, 4, 1).unwrap();
            let mut cmds = Vec::new();
            push_leaf(&mut cmds, 1, d3d_red, 0, 1.0, &[]);
            cmds.push(CMD_BEGIN_GROUP);
            cmds.push(3); // Screen blend -> CompositeLayer
            cmds.push(0);
            cmds.push(0);
            cmds.push(0.75f32.to_bits());
            cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
            cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
            cmds.push(0);
            push_leaf(&mut cmds, 1, d3d_blue, 0, 1.0, &[]);
            cmds.push(CMD_END_GROUP);
            assert!(d3d.draw_canvas_scene(&mut d3d_large, 1, 190, 150, [1.0, 0.0, 1.0, 0.0], &cmds));
            assert_eq!(d3d.backend.device_removed_reason(), 0);

            // Step 2: Render into smaller 113 x 97 4x MSAA target (`cap = 128 x 128 != snapshot 190 x 150`).
            let info = d3d.backend.ensure_target(&mut d3d_small, 113, 97, 4, 1).unwrap();
            let _ = sw.backend.ensure_target(&mut sw_small, 113, 97, 0, info.effective_scale);
            for _ in 0..8 {
                assert!(d3d.draw_canvas_scene(&mut d3d_small, info.effective_scale, 113, 97, [1.0, 0.0, 1.0, 0.0], &cmds));
                assert_eq!(d3d.backend.device_removed_reason(), 0);
                d3d.backend.notify_target_state(&mut d3d_small, D3D12_RESOURCE_STATE_COPY_SOURCE);
            }

            let mut sw_cmds = Vec::new();
            push_leaf(&mut sw_cmds, 1, sw_red, 0, 1.0, &[]);
            sw_cmds.push(CMD_BEGIN_GROUP);
            sw_cmds.push(3);
            sw_cmds.push(0);
            sw_cmds.push(0);
            sw_cmds.push(0.75f32.to_bits());
            sw_cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
            sw_cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
            sw_cmds.push(0);
            push_leaf(&mut sw_cmds, 1, sw_blue, 0, 1.0, &[]);
            sw_cmds.push(CMD_END_GROUP);
            assert!(sw.draw_canvas_scene(&mut sw_small, 1, 113, 97, [1.0, 0.0, 1.0, 0.0], &sw_cmds));

            let mut d3d_px = vec![0u8; 113 * 97 * 4];
            let mut sw_px = vec![0u8; 113 * 97 * 4];
            assert!(d3d.backend.read_target_pixels(&mut d3d_small, 113, 97, &mut d3d_px));
            assert!(sw.backend.read_target_pixels(&mut sw_small, 113, 97, &mut sw_px));
            let off = (48 * 113 + 56) * 4;
            for c in 0..4 {
                let diff = (d3d_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                assert!(diff <= 3, "MSAA CompositeLayer pixel mismatch ch {c}: d3d={} sw={}", d3d_px[off + c], sw_px[off + c]);
            }

            d3d.backend.destroy_target(d3d_large);
            d3d.backend.destroy_target(d3d_small);
            sw.backend.destroy_target(sw_small);
            assert_eq!(d3d.backend.device_removed_reason(), 0);
            drop(d3d);
            com_release(queue);
            com_release(device);
        }
    }
}
