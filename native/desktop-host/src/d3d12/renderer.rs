//! Native Direct3D 12 zero-copy editor overlay renderer, frame pacing,
//! upload ring management, and draw-call encoding.

use super::resources::{
    compile_overlay_shaders, create_committed_buffer, create_descriptor_heap, create_graphics_pso,
    create_overlay_root_signature, heap_cpu_start, res_gpu_va, res_map, res_unmap, CachedDsv,
    LineUniforms, OverlayShaders, PointUniforms, PsoKey, SolidUniforms, UploadPage,
    D3D12_CLEAR_FLAG_STENCIL, D3D12_CLEAR_VALUE, D3D12_CLEAR_VALUE_UNION,
    D3D12_CPU_DESCRIPTOR_HANDLE, D3D12_DEPTH_STENCIL_VALUE, D3D12_DESCRIPTOR_HEAP_TYPE_DSV,
    D3D12_DESCRIPTOR_HEAP_TYPE_RTV, D3D12_HEAP_PROPERTIES, D3D12_HEAP_TYPE_DEFAULT,
    D3D12_HEAP_TYPE_UPLOAD, D3D12_INDEX_BUFFER_VIEW, D3D12_RECT, D3D12_RESOURCE_BARRIER,
    D3D12_RESOURCE_DESC, D3D12_RESOURCE_DIMENSION_TEXTURE2D, D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL,
    D3D12_RESOURCE_STATE_DEPTH_WRITE, D3D12_RESOURCE_STATE_RENDER_TARGET,
    D3D12_RESOURCE_TRANSITION_BARRIER, D3D12_TEXTURE_LAYOUT_UNKNOWN, D3D12_VERTEX_BUFFER_VIEW,
    D3D12_VIEWPORT, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST, D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP,
    DXGI_FORMAT_D24_UNORM_S8_UINT, DXGI_FORMAT_R32_UINT, MAX_CACHED_STENCILS, MAX_DSVS,
    MAX_FRAMES_IN_FLIGHT, RTV_RING_SLOTS,
};
use super::{
    com_add_ref, com_release, vtable_slot, CloseHandle, CreateEventA, WaitForSingleObject, BOOL,
    D3D12_COMMAND_LIST_TYPE_DIRECT, D3D12_RESOURCE_STATE_COMMON, DXGI_FORMAT_R8G8B8A8_UNORM,
    DXGI_SAMPLE_DESC, GUID, HRESULT, IID_ID3D12_COMMAND_ALLOCATOR, IID_ID3D12_FENCE,
    IID_ID3D12_GRAPHICS_COMMAND_LIST, IID_ID3D12_RESOURCE,
};
use crate::overlay::{lower_overlay_commands, OverlayOp, OverlayScratch};
use std::collections::{HashMap, VecDeque};
use std::ffi::c_void;
use std::ptr;

pub struct D3d12Overlay {
    device: *mut c_void,
    queue: *mut c_void,
    fence: *mut c_void,
    fence_event: *mut c_void,
    next_fence_val: u64,
    recording_cmd_list: bool,
    cmd_list: *mut c_void,
    allocators: Vec<(u64, *mut c_void)>,
    frame_fences: VecDeque<u64>,
    root_sig: *mut c_void,
    shaders: OverlayShaders,
    psos: HashMap<PsoKey, *mut c_void>,
    rtv_heap: *mut c_void,
    dsv_heap: *mut c_void,
    rtv_inc: usize,
    dsv_inc: usize,
    rtv_cursor: u32,
    free_dsvs: Vec<u32>,
    next_dsv: u32,
    stencil_cache: HashMap<(u32, u32), CachedDsv>,
    stencil_lru_seq: u64,
    target_states: HashMap<u64, u32>,
    upload_pages: Vec<UploadPage>,
    active_upload: Option<usize>,
    retired: Vec<(u64, *mut c_void)>,
    retired_dsvs: Vec<(u64, u32)>,
    scratch: OverlayScratch,
    ops: Vec<OverlayOp>,
}

impl Drop for D3d12Overlay {
    fn drop(&mut self) {
        unsafe {
            self.wait_idle();
            for (_, res) in self.retired.drain(..) {
                com_release(res);
            }
            for (_, ds) in self.stencil_cache.drain() {
                com_release(ds.ds_res);
            }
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

impl D3d12Overlay {
    pub fn new(d3d12_device: u64, d3d12_queue: u64) -> Result<Self, String> {
        if d3d12_device == 0 || d3d12_queue == 0 {
            return Err("Direct3D 12 device or command queue pointer is null".to_string());
        }
        unsafe {
            let device = d3d12_device as *mut c_void;
            let queue = d3d12_queue as *mut c_void;
            com_add_ref(device);
            com_add_ref(queue);

            // RAII cleanup guard for partial initialization failures.
            struct ComCleanup(Vec<*mut c_void>);
            impl ComCleanup {
                fn track(&mut self, p: *mut c_void) -> *mut c_void {
                    if !p.is_null() {
                        self.0.push(p);
                    }
                    p
                }
                fn disarm(&mut self) {
                    self.0.clear();
                }
            }
            impl Drop for ComCleanup {
                fn drop(&mut self) {
                    for p in self.0.drain(..).rev() {
                        unsafe { com_release(p) };
                    }
                }
            }
            let mut cleanup = ComCleanup(vec![device, queue]);

            let shaders = compile_overlay_shaders()?;
            let root_sig = cleanup.track(create_overlay_root_signature(device)?);

            let create_fence: unsafe extern "system" fn(
                *mut c_void,
                u64,
                u32,
                *const GUID,
                *mut *mut c_void,
            ) -> HRESULT = std::mem::transmute(vtable_slot(device, 36));
            let mut fence: *mut c_void = ptr::null_mut();
            if create_fence(device, 0, 0, &IID_ID3D12_FENCE, &mut fence) < 0 || fence.is_null() {
                return Err("D3D12 CreateFence failed".to_string());
            }
            cleanup.track(fence);

            let create_alloc: unsafe extern "system" fn(
                *mut c_void,
                u32,
                *const GUID,
                *mut *mut c_void,
            ) -> HRESULT = std::mem::transmute(vtable_slot(device, 9));
            let mut alloc0: *mut c_void = ptr::null_mut();
            if create_alloc(
                device,
                D3D12_COMMAND_LIST_TYPE_DIRECT,
                &IID_ID3D12_COMMAND_ALLOCATOR,
                &mut alloc0,
            ) < 0
                || alloc0.is_null()
            {
                return Err("D3D12 CreateCommandAllocator failed".to_string());
            }
            cleanup.track(alloc0);

            let create_cl: unsafe extern "system" fn(
                *mut c_void,
                u32,
                u32,
                *mut c_void,
                *mut c_void,
                *const GUID,
                *mut *mut c_void,
            ) -> HRESULT = std::mem::transmute(vtable_slot(device, 12));
            let mut cmd_list: *mut c_void = ptr::null_mut();
            if create_cl(
                device,
                0,
                D3D12_COMMAND_LIST_TYPE_DIRECT,
                alloc0,
                ptr::null_mut(),
                &IID_ID3D12_GRAPHICS_COMMAND_LIST,
                &mut cmd_list,
            ) < 0
                || cmd_list.is_null()
            {
                return Err("D3D12 CreateCommandList failed".to_string());
            }
            cleanup.track(cmd_list);
            let close_cl: unsafe extern "system" fn(*mut c_void) -> HRESULT =
                std::mem::transmute(vtable_slot(cmd_list, 9));
            let _ = close_cl(cmd_list);

            let rtv_heap = cleanup.track(create_descriptor_heap(
                device,
                D3D12_DESCRIPTOR_HEAP_TYPE_RTV,
                RTV_RING_SLOTS,
            )?);
            let dsv_heap = cleanup.track(create_descriptor_heap(
                device,
                D3D12_DESCRIPTOR_HEAP_TYPE_DSV,
                MAX_DSVS,
            )?);

            let get_inc: unsafe extern "system" fn(*mut c_void, u32) -> u32 =
                std::mem::transmute(vtable_slot(device, 15));
            let rtv_inc = get_inc(device, D3D12_DESCRIPTOR_HEAP_TYPE_RTV) as usize;
            let dsv_inc = get_inc(device, D3D12_DESCRIPTOR_HEAP_TYPE_DSV) as usize;

            let fence_event = CreateEventA(ptr::null_mut(), 0, 0, ptr::null());
            cleanup.disarm();

            let overlay = Self {
                device,
                queue,
                fence,
                fence_event,
                next_fence_val: 1,
                recording_cmd_list: false,
                cmd_list,
                allocators: vec![(0, alloc0)],
                frame_fences: VecDeque::new(),
                root_sig,
                shaders,
                psos: HashMap::new(),
                rtv_heap,
                dsv_heap,
                rtv_inc,
                dsv_inc,
                rtv_cursor: 0,
                free_dsvs: Vec::new(),
                next_dsv: 0,
                stencil_cache: HashMap::new(),
                stencil_lru_seq: 0,
                target_states: HashMap::new(),
                upload_pages: Vec::new(),
                active_upload: None,
                retired: Vec::new(),
                retired_dsvs: Vec::new(),
                scratch: OverlayScratch::default(),
                ops: Vec::new(),
            };

            let removed = overlay.device_removed_reason();
            if removed != 0 {
                return Err(format!(
                    "D3D12 device removed during overlay initialization: 0x{:08x}",
                    removed as u32
                ));
            }
            Ok(overlay)
        }
    }

    pub fn notify_target_state(&mut self, native_target_handle: u64, resource_state: u32) {
        if native_target_handle == 0 {
            return;
        }
        if resource_state == D3D12_RESOURCE_STATE_COMMON {
            self.target_states.remove(&native_target_handle);
        } else {
            self.target_states
                .insert(native_target_handle, resource_state);
        }
    }

    #[inline]
    unsafe fn device_removed_reason(&self) -> HRESULT {
        let f: unsafe extern "system" fn(*mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(self.device, 37));
        f(self.device)
    }

    #[inline]
    unsafe fn is_device_removed(&self) -> bool {
        self.device_removed_reason() != 0
    }

    unsafe fn fence_completed(&self) -> u64 {
        let f: unsafe extern "system" fn(*mut c_void) -> u64 =
            std::mem::transmute(vtable_slot(self.fence, 8));
        f(self.fence)
    }

    unsafe fn signal_queue(&mut self) -> u64 {
        let val = self.next_fence_val;
        self.next_fence_val += 1;
        let sig: unsafe extern "system" fn(*mut c_void, *mut c_void, u64) -> HRESULT =
            std::mem::transmute(vtable_slot(self.queue, 14));
        if sig(self.queue, self.fence, val) < 0 {
            return self.fence_completed();
        }
        val
    }

    unsafe fn wait_fence(&self, val: u64) {
        self.wait_fence_timeout(val, 500);
    }

    unsafe fn wait_fence_timeout(&self, val: u64, timeout_ms: u32) {
        if val == 0 || self.is_device_removed() {
            return;
        }
        let completed = self.fence_completed();
        if completed == u64::MAX || completed >= val {
            return;
        }
        let set_ev: unsafe extern "system" fn(*mut c_void, u64, *mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(self.fence, 9));
        if set_ev(self.fence, val, self.fence_event) == 0 && !self.fence_event.is_null() {
            WaitForSingleObject(self.fence_event, timeout_ms);
        }
    }

    unsafe fn wait_idle(&mut self) {
        if self.is_device_removed() {
            return;
        }
        let v = self.signal_queue();
        self.wait_fence_timeout(v, 2000);
    }

    #[inline]
    fn pending_retire_fence(&self) -> u64 {
        if self.recording_cmd_list {
            self.next_fence_val
        } else {
            self.next_fence_val.saturating_sub(1)
        }
    }

    unsafe fn reclaim_completed(&mut self) {
        let done = if self.is_device_removed() {
            u64::MAX
        } else {
            self.fence_completed()
        };
        let mut i = 0;
        while i < self.retired.len() {
            if self.retired[i].0 <= done {
                let (_, res) = self.retired.swap_remove(i);
                com_release(res);
            } else {
                i += 1;
            }
        }
        let mut di = 0;
        while di < self.retired_dsvs.len() {
            if self.retired_dsvs[di].0 <= done {
                let (_, slot) = self.retired_dsvs.swap_remove(di);
                self.free_dsvs.push(slot);
            } else {
                di += 1;
            }
        }
        while let Some(&fv) = self.frame_fences.front() {
            if fv <= done {
                self.frame_fences.pop_front();
            } else {
                break;
            }
        }
        for page in &mut self.upload_pages {
            if page.fence_val != 0 && page.fence_val <= done {
                page.used = 0;
                page.fence_val = 0;
            }
        }
        if !self.recording_cmd_list {
            self.active_upload = None;
        }
    }

    unsafe fn acquire_allocator(&mut self) -> Option<(usize, *mut c_void)> {
        let done = self.fence_completed();
        for (i, &(fv, alloc)) in self.allocators.iter().enumerate() {
            if fv <= done {
                let reset_f: unsafe extern "system" fn(*mut c_void) -> HRESULT =
                    std::mem::transmute(vtable_slot(alloc, 8));
                if reset_f(alloc) == 0 {
                    return Some((i, alloc));
                }
            }
        }
        let create_alloc: unsafe extern "system" fn(
            *mut c_void,
            u32,
            *const GUID,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 9));
        let mut alloc: *mut c_void = ptr::null_mut();
        if create_alloc(
            self.device,
            D3D12_COMMAND_LIST_TYPE_DIRECT,
            &IID_ID3D12_COMMAND_ALLOCATOR,
            &mut alloc,
        ) < 0
            || alloc.is_null()
        {
            return None;
        }
        let idx = self.allocators.len();
        self.allocators.push((0, alloc));
        Some((idx, alloc))
    }

    unsafe fn begin_cmd_list(&mut self) -> Option<usize> {
        if self.is_device_removed() {
            return None;
        }
        let (idx, alloc) = self.acquire_allocator()?;
        let reset_cl: unsafe extern "system" fn(*mut c_void, *mut c_void, *mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(self.cmd_list, 10));
        if reset_cl(self.cmd_list, alloc, ptr::null_mut()) < 0 {
            return None;
        }
        self.recording_cmd_list = true;
        Some(idx)
    }

    unsafe fn submit_cmd_list(&mut self, alloc_idx: usize) -> u64 {
        self.recording_cmd_list = false;
        let close_cl: unsafe extern "system" fn(*mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(self.cmd_list, 9));
        let _ = close_cl(self.cmd_list);
        let exec_f: unsafe extern "system" fn(*mut c_void, u32, *const *mut c_void) =
            std::mem::transmute(vtable_slot(self.queue, 10));
        let lists = [self.cmd_list];
        exec_f(self.queue, 1, lists.as_ptr());
        let fv = self.signal_queue();
        self.allocators[alloc_idx].0 = fv;
        for p in &mut self.upload_pages {
            if p.used > 0 && p.fence_val == 0 {
                p.fence_val = fv;
            }
        }
        self.active_upload = None;
        fv
    }

    unsafe fn alloc_upload_raw(
        &mut self,
        size: usize,
        align: usize,
    ) -> Option<(*mut u8, u64)> {
        let size = size.max(16);
        let mask = align.max(1) - 1;
        if let Some(idx) = self.active_upload {
            let p = &mut self.upload_pages[idx];
            let off = (p.used + mask) & !mask;
            if off + size <= p.cap {
                p.used = off + size;
                return Some((p.cpu_ptr.add(off), p.gpu_va + off as u64));
            }
        }
        let done = self.fence_completed();
        for (idx, p) in self.upload_pages.iter_mut().enumerate() {
            if p.fence_val <= done {
                if p.fence_val != 0 {
                    p.used = 0;
                    p.fence_val = 0;
                }
                let off = (p.used + mask) & !mask;
                if off + size <= p.cap {
                    p.used = off + size;
                    self.active_upload = Some(idx);
                    return Some((p.cpu_ptr.add(off), p.gpu_va + off as u64));
                }
            }
        }
        let cap = ((size + mask) & !mask).max(1024 * 1024);
        let res = create_committed_buffer(self.device, cap as u64, D3D12_HEAP_TYPE_UPLOAD)?;
        let Some(cpu_ptr) = res_map(res) else {
            com_release(res);
            return None;
        };
        let gpu_va = res_gpu_va(res);
        let idx = self.upload_pages.len();
        self.upload_pages.push(UploadPage {
            resource: res,
            cpu_ptr,
            gpu_va,
            cap,
            used: size,
            fence_val: 0,
        });
        self.active_upload = Some(idx);
        Some((cpu_ptr, gpu_va))
    }

    unsafe fn upload_cbv<T: Copy>(&mut self, val: &T) -> Option<u64> {
        let bytes = std::mem::size_of::<T>();
        let (dst, va) = self.alloc_upload_raw(bytes, 256)?;
        ptr::copy_nonoverlapping(val as *const T as *const u8, dst, bytes);
        Some(va)
    }

    unsafe fn upload_slice(&mut self, data: &[u8], align: usize) -> Option<u64> {
        let (dst, va) = self.alloc_upload_raw(data.len(), align)?;
        if !data.is_empty() {
            ptr::copy_nonoverlapping(data.as_ptr(), dst, data.len());
        }
        Some(va)
    }

    unsafe fn ensure_stencil_dsv(&mut self, w: u32, h: u32) -> Option<D3D12_CPU_DESCRIPTOR_HANDLE> {
        self.stencil_lru_seq = self.stencil_lru_seq.wrapping_add(1);
        let seq = self.stencil_lru_seq;
        if let Some(entry) = self.stencil_cache.get_mut(&(w, h)) {
            entry.last_used = seq;
            let slot = entry.dsv_slot;
            return Some(self.dsv_handle(slot));
        }

        if self.stencil_cache.len() >= MAX_CACHED_STENCILS {
            if let Some((&evict_key, _)) = self
                .stencil_cache
                .iter()
                .min_by_key(|(_, v)| v.last_used)
            {
                if let Some(old) = self.stencil_cache.remove(&evict_key) {
                    let fv = self.pending_retire_fence();
                    self.retired.push((fv, old.ds_res));
                    self.retired_dsvs.push((fv, old.dsv_slot));
                }
            }
        }

        let hp = D3D12_HEAP_PROPERTIES {
            Type: D3D12_HEAP_TYPE_DEFAULT,
            CPUPageProperty: 0,
            MemoryPoolPreference: 0,
            CreationNodeMask: 1,
            VisibleNodeMask: 1,
        };
        let rd = D3D12_RESOURCE_DESC {
            Dimension: D3D12_RESOURCE_DIMENSION_TEXTURE2D,
            Alignment: 0,
            Width: w.max(1) as u64,
            Height: h.max(1),
            DepthOrArraySize: 1,
            MipLevels: 1,
            Format: DXGI_FORMAT_D24_UNORM_S8_UINT,
            SampleDesc: DXGI_SAMPLE_DESC {
                Count: 1,
                Quality: 0,
            },
            Layout: D3D12_TEXTURE_LAYOUT_UNKNOWN,
            Flags: D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL,
        };
        let ds_clear = D3D12_CLEAR_VALUE {
            Format: DXGI_FORMAT_D24_UNORM_S8_UINT,
            Value: D3D12_CLEAR_VALUE_UNION {
                DepthStencil: D3D12_DEPTH_STENCIL_VALUE {
                    Depth: 1.0,
                    Stencil: 0,
                },
            },
        };
        let create_res: unsafe extern "system" fn(
            *mut c_void,
            *const D3D12_HEAP_PROPERTIES,
            u32,
            *const D3D12_RESOURCE_DESC,
            u32,
            *const D3D12_CLEAR_VALUE,
            *const GUID,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 27));
        let mut ds_res: *mut c_void = ptr::null_mut();
        if create_res(
            self.device,
            &hp,
            0,
            &rd,
            D3D12_RESOURCE_STATE_DEPTH_WRITE,
            &ds_clear,
            &IID_ID3D12_RESOURCE,
            &mut ds_res,
        ) != 0
            || ds_res.is_null()
        {
            return None;
        }

        let slot = if let Some(s) = self.free_dsvs.pop() {
            s
        } else if self.next_dsv < MAX_DSVS {
            let s = self.next_dsv;
            self.next_dsv += 1;
            s
        } else {
            com_release(ds_res);
            return None;
        };
        let create_dsv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const c_void,
            D3D12_CPU_DESCRIPTOR_HANDLE,
        ) = std::mem::transmute(vtable_slot(self.device, 21));
        let dsv_h = self.dsv_handle(slot);
        create_dsv(self.device, ds_res, ptr::null(), dsv_h);

        self.stencil_cache.insert(
            (w, h),
            CachedDsv {
                ds_res,
                dsv_slot: slot,
                last_used: seq,
            },
        );
        Some(dsv_h)
    }

    #[inline]
    unsafe fn rtv_handle(&self, slot: u32) -> D3D12_CPU_DESCRIPTOR_HANDLE {
        D3D12_CPU_DESCRIPTOR_HANDLE {
            ptr: heap_cpu_start(self.rtv_heap).ptr + (slot as usize) * self.rtv_inc,
        }
    }

    #[inline]
    unsafe fn dsv_handle(&self, slot: u32) -> D3D12_CPU_DESCRIPTOR_HANDLE {
        D3D12_CPU_DESCRIPTOR_HANDLE {
            ptr: heap_cpu_start(self.dsv_heap).ptr + (slot as usize) * self.dsv_inc,
        }
    }

    #[inline]
    unsafe fn emit_barrier(&self, res: *mut c_void, before: u32, after: u32) {
        if before == after || res.is_null() {
            return;
        }
        let b = D3D12_RESOURCE_BARRIER {
            Type: 0,
            Flags: 0,
            Transition: D3D12_RESOURCE_TRANSITION_BARRIER {
                pResource: res,
                Subresource: 0xffffffff,
                StateBefore: before,
                StateAfter: after,
            },
        };
        let rb: unsafe extern "system" fn(*mut c_void, u32, *const D3D12_RESOURCE_BARRIER) =
            std::mem::transmute(vtable_slot(self.cmd_list, 26));
        rb(self.cmd_list, 1, &b);
    }

    unsafe fn pso_for(&mut self, key: PsoKey) -> Option<*mut c_void> {
        if let Some(&pso) = self.psos.get(&key) {
            return Some(pso);
        }
        let pso = create_graphics_pso(self.device, self.root_sig, &self.shaders, key)?;
        self.psos.insert(key, pso);
        Some(pso)
    }

    pub fn draw(
        &mut self,
        native_target_handle: u64,
        target_capacity_w: u32,
        target_capacity_h: u32,
        native_format: i32,
        logical_w: u32,
        logical_h: u32,
        transform: [f32; 4],
        commands: &[u32],
    ) -> bool {
        if native_target_handle == 0
            || target_capacity_w == 0
            || target_capacity_h == 0
            || logical_w == 0
            || logical_h == 0
            || logical_w > target_capacity_w
            || logical_h > target_capacity_h
        {
            return false;
        }
        if !lower_overlay_commands(commands, &mut self.scratch, &mut self.ops) {
            return false;
        }
        if self.ops.is_empty() {
            return true;
        }

        let rtv_format = if native_format > 0 {
            native_format as u32
        } else {
            DXGI_FORMAT_R8G8B8A8_UNORM
        };

        unsafe {
            if self.is_device_removed() {
                return false;
            }
            self.reclaim_completed();
            while self.frame_fences.len() >= MAX_FRAMES_IN_FLIGHT {
                if let Some(oldest) = self.frame_fences.pop_front() {
                    self.wait_fence(oldest);
                } else {
                    break;
                }
                if self.is_device_removed() {
                    return false;
                }
            }
            self.reclaim_completed();

            let Some(alloc_idx) = self.begin_cmd_list() else {
                return false;
            };
            let target_res = native_target_handle as *mut c_void;
            com_add_ref(target_res);

            let Some(dsv_h) = self.ensure_stencil_dsv(target_capacity_w, target_capacity_h) else {
                let fv = self.submit_cmd_list(alloc_idx);
                self.retired.push((fv, target_res));
                return false;
            };

            let rtv_slot = self.rtv_cursor;
            self.rtv_cursor = (self.rtv_cursor + 1) % RTV_RING_SLOTS;
            let rtv_h = self.rtv_handle(rtv_slot);
            let create_rtv: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const c_void,
                D3D12_CPU_DESCRIPTOR_HANDLE,
            ) = std::mem::transmute(vtable_slot(self.device, 20));
            create_rtv(self.device, target_res, ptr::null(), rtv_h);

            let ext_state = self
                .target_states
                .get(&native_target_handle)
                .copied()
                .unwrap_or(D3D12_RESOURCE_STATE_COMMON);
            self.emit_barrier(target_res, ext_state, D3D12_RESOURCE_STATE_RENDER_TARGET);

            let set_root_sig: unsafe extern "system" fn(*mut c_void, *mut c_void) =
                std::mem::transmute(vtable_slot(self.cmd_list, 30));
            let set_root_cbv: unsafe extern "system" fn(*mut c_void, u32, u64) =
                std::mem::transmute(vtable_slot(self.cmd_list, 38));
            let set_pso: unsafe extern "system" fn(*mut c_void, *mut c_void) =
                std::mem::transmute(vtable_slot(self.cmd_list, 25));
            let set_topo: unsafe extern "system" fn(*mut c_void, u32) =
                std::mem::transmute(vtable_slot(self.cmd_list, 20));
            let set_vp: unsafe extern "system" fn(*mut c_void, u32, *const D3D12_VIEWPORT) =
                std::mem::transmute(vtable_slot(self.cmd_list, 21));
            let set_sc: unsafe extern "system" fn(*mut c_void, u32, *const D3D12_RECT) =
                std::mem::transmute(vtable_slot(self.cmd_list, 22));
            let set_st_ref: unsafe extern "system" fn(*mut c_void, u32) =
                std::mem::transmute(vtable_slot(self.cmd_list, 24));
            let set_vb: unsafe extern "system" fn(
                *mut c_void,
                u32,
                u32,
                *const D3D12_VERTEX_BUFFER_VIEW,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 44));
            let set_ib: unsafe extern "system" fn(*mut c_void, *const D3D12_INDEX_BUFFER_VIEW) =
                std::mem::transmute(vtable_slot(self.cmd_list, 43));
            let om_set_rt: unsafe extern "system" fn(
                *mut c_void,
                u32,
                *const D3D12_CPU_DESCRIPTOR_HANDLE,
                BOOL,
                *const D3D12_CPU_DESCRIPTOR_HANDLE,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 46));
            let clear_dsv: unsafe extern "system" fn(
                *mut c_void,
                D3D12_CPU_DESCRIPTOR_HANDLE,
                u32,
                f32,
                u8,
                u32,
                *const D3D12_RECT,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 47));
            let draw_inst: unsafe extern "system" fn(*mut c_void, u32, u32, u32, u32) =
                std::mem::transmute(vtable_slot(self.cmd_list, 12));
            let draw_idx: unsafe extern "system" fn(*mut c_void, u32, u32, u32, i32, u32) =
                std::mem::transmute(vtable_slot(self.cmd_list, 13));

            set_root_sig(self.cmd_list, self.root_sig);
            om_set_rt(self.cmd_list, 1, &rtv_h, 0, &dsv_h);
            // NEVER clear color (LoadOp = Load); only clear stencil to 0.
            clear_dsv(
                self.cmd_list,
                dsv_h,
                D3D12_CLEAR_FLAG_STENCIL,
                1.0,
                0,
                0,
                ptr::null(),
            );

            let vp = D3D12_VIEWPORT {
                TopLeftX: 0.0,
                TopLeftY: 0.0,
                Width: logical_w as f32,
                Height: logical_h as f32,
                MinDepth: 0.0,
                MaxDepth: 1.0,
            };
            set_vp(self.cmd_list, 1, &vp);
            let sc = D3D12_RECT {
                left: 0,
                top: 0,
                right: logical_w as i32,
                bottom: logical_h as i32,
            };
            set_sc(self.cmd_list, 1, &sc);

            let ops_len = self.ops.len();
            for op_idx in 0..ops_len {
                let op = self.ops[op_idx];
                match op {
                    OverlayOp::ClearStencil => {
                        clear_dsv(
                            self.cmd_list,
                            dsv_h,
                            D3D12_CLEAR_FLAG_STENCIL,
                            1.0,
                            0,
                            0,
                            ptr::null(),
                        );
                    }
                    OverlayOp::DrawLines {
                        seg_offset,
                        seg_count,
                        width_px,
                        color_premul,
                        once_stencil,
                    } => {
                        if seg_count == 0 {
                            continue;
                        }
                        let seg_bytes = std::slice::from_raw_parts(
                            self.scratch.floats[seg_offset..].as_ptr() as *const u8,
                            seg_count * 16,
                        );
                        let Some(vb_va) = self.upload_slice(seg_bytes, 16) else {
                            continue;
                        };
                        let st_code = if once_stencil { 3 } else { 0 };
                        let Some(pso) = self.pso_for(PsoKey {
                            program: 1,
                            rtv_format,
                            stencil: st_code,
                            color_write: true,
                        }) else {
                            continue;
                        };
                        let uni = LineUniforms {
                            transform,
                            target_size: [logical_w as f32, logical_h as f32],
                            width_px,
                            once_flag: if once_stencil { 1.0 } else { 0.0 },
                            color_premul,
                        };
                        let Some(cbv_va) = self.upload_cbv(&uni) else { continue };
                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP);
                        if st_code != 0 {
                            set_st_ref(self.cmd_list, 0);
                        }
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        let vbv = D3D12_VERTEX_BUFFER_VIEW {
                            BufferLocation: vb_va,
                            SizeInBytes: seg_bytes.len() as u32,
                            StrideInBytes: 16,
                        };
                        set_vb(self.cmd_list, 0, 1, &vbv);
                        draw_inst(self.cmd_list, 4, seg_count as u32, 0, 0);
                    }
                    OverlayOp::DrawPoints {
                        pt_offset,
                        pt_count,
                        radius_px,
                        ring_px,
                        fill_premul,
                        stroke_premul,
                        once_stencil,
                    } => {
                        if pt_count == 0 {
                            continue;
                        }
                        let pt_bytes = std::slice::from_raw_parts(
                            self.scratch.floats[pt_offset..].as_ptr() as *const u8,
                            pt_count * 8,
                        );
                        let Some(vb_va) = self.upload_slice(pt_bytes, 16) else {
                            continue;
                        };
                        let st_code = if once_stencil { 3 } else { 0 };
                        let Some(pso) = self.pso_for(PsoKey {
                            program: 2,
                            rtv_format,
                            stencil: st_code,
                            color_write: true,
                        }) else {
                            continue;
                        };
                        let uni = PointUniforms {
                            transform,
                            target_size: [logical_w as f32, logical_h as f32],
                            radius_px,
                            ring_px,
                            fill_premul,
                            stroke_premul,
                            once_flag: if once_stencil { 1.0 } else { 0.0 },
                            _pad: [0.0; 3],
                        };
                        let Some(cbv_va) = self.upload_cbv(&uni) else { continue };
                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP);
                        if st_code != 0 {
                            set_st_ref(self.cmd_list, 0);
                        }
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        let vbv = D3D12_VERTEX_BUFFER_VIEW {
                            BufferLocation: vb_va,
                            SizeInBytes: pt_bytes.len() as u32,
                            StrideInBytes: 8,
                        };
                        set_vb(self.cmd_list, 0, 1, &vbv);
                        draw_inst(self.cmd_list, 4, pt_count as u32, 0, 0);
                    }
                    OverlayOp::FillInvertEvenOdd {
                        pos_offset,
                        pos_len,
                        idx_offset,
                        idx_len,
                    } => {
                        if pos_len == 0 || idx_len == 0 {
                            continue;
                        }
                        let pos_bytes = std::slice::from_raw_parts(
                            self.scratch.floats[pos_offset..].as_ptr() as *const u8,
                            pos_len * 4,
                        );
                        let idx_bytes = std::slice::from_raw_parts(
                            self.scratch.indices[idx_offset..].as_ptr() as *const u8,
                            idx_len * 4,
                        );
                        let (Some(p_va), Some(i_va)) = (
                            self.upload_slice(pos_bytes, 16),
                            self.upload_slice(idx_bytes, 16),
                        ) else {
                            continue;
                        };
                        let Some(pso) = self.pso_for(PsoKey {
                            program: 0,
                            rtv_format,
                            stencil: 1,
                            color_write: false,
                        }) else {
                            continue;
                        };
                        let uni = SolidUniforms {
                            transform,
                            target_size: [logical_w as f32, logical_h as f32],
                            _pad0: [0.0; 2],
                            solid_rgba: [0.0; 4],
                        };
                        let Some(cbv_va) = self.upload_cbv(&uni) else { continue };
                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        set_st_ref(self.cmd_list, 0);
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        let vbv = D3D12_VERTEX_BUFFER_VIEW {
                            BufferLocation: p_va,
                            SizeInBytes: pos_bytes.len() as u32,
                            StrideInBytes: 8,
                        };
                        let ibv = D3D12_INDEX_BUFFER_VIEW {
                            BufferLocation: i_va,
                            SizeInBytes: idx_bytes.len() as u32,
                            Format: DXGI_FORMAT_R32_UINT,
                        };
                        set_vb(self.cmd_list, 0, 1, &vbv);
                        set_ib(self.cmd_list, &ibv);
                        draw_idx(self.cmd_list, idx_len as u32, 1, 0, 0, 0);
                    }
                    OverlayOp::FillCoverEvenOdd {
                        pos_offset,
                        pos_len,
                        idx_offset,
                        idx_len,
                        color_premul,
                    } => {
                        if pos_len == 0 || idx_len == 0 {
                            continue;
                        }
                        let pos_bytes = std::slice::from_raw_parts(
                            self.scratch.floats[pos_offset..].as_ptr() as *const u8,
                            pos_len * 4,
                        );
                        let idx_bytes = std::slice::from_raw_parts(
                            self.scratch.indices[idx_offset..].as_ptr() as *const u8,
                            idx_len * 4,
                        );
                        let (Some(p_va), Some(i_va)) = (
                            self.upload_slice(pos_bytes, 16),
                            self.upload_slice(idx_bytes, 16),
                        ) else {
                            continue;
                        };
                        let Some(pso) = self.pso_for(PsoKey {
                            program: 0,
                            rtv_format,
                            stencil: 2,
                            color_write: true,
                        }) else {
                            continue;
                        };
                        let uni = SolidUniforms {
                            transform,
                            target_size: [logical_w as f32, logical_h as f32],
                            _pad0: [0.0; 2],
                            solid_rgba: color_premul,
                        };
                        let Some(cbv_va) = self.upload_cbv(&uni) else { continue };
                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        set_st_ref(self.cmd_list, 0);
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        let vbv = D3D12_VERTEX_BUFFER_VIEW {
                            BufferLocation: p_va,
                            SizeInBytes: pos_bytes.len() as u32,
                            StrideInBytes: 8,
                        };
                        let ibv = D3D12_INDEX_BUFFER_VIEW {
                            BufferLocation: i_va,
                            SizeInBytes: idx_bytes.len() as u32,
                            Format: DXGI_FORMAT_R32_UINT,
                        };
                        set_vb(self.cmd_list, 0, 1, &vbv);
                        set_ib(self.cmd_list, &ibv);
                        draw_idx(self.cmd_list, idx_len as u32, 1, 0, 0, 0);
                    }
                }
            }

            self.emit_barrier(target_res, D3D12_RESOURCE_STATE_RENDER_TARGET, ext_state);
            let fv = self.submit_cmd_list(alloc_idx);
            self.retired.push((fv, target_res));
            self.frame_fences.push_back(fv);
            !self.is_device_removed()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::super::create_hw_device_and_queue;
    use super::super::resources::{
        D3D12_HEAP_TYPE_READBACK, D3D12_RESOURCE_DIMENSION_BUFFER,
        D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET, D3D12_RESOURCE_FLAG_NONE,
        D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_STATE_COPY_SOURCE,
        D3D12_TEXTURE_LAYOUT_ROW_MAJOR, DXGI_FORMAT_UNKNOWN,
    };
    use super::*;
    use crate::overlay::{CMD_FILL_BATCH, CMD_LINE_BATCH, CMD_POINT_BATCH, CMD_POLYLINE_BATCH};
    use crate::software::draw_overlay_software;
    use std::ffi::c_char;

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct D3D12_SUBRESOURCE_FOOTPRINT {
        Format: u32,
        Width: u32,
        Height: u32,
        Depth: u32,
        RowPitch: u32,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct D3D12_PLACED_SUBRESOURCE_FOOTPRINT {
        Offset: u64,
        Footprint: D3D12_SUBRESOURCE_FOOTPRINT,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    union D3D12_TEXTURE_COPY_LOCATION_UNION {
        PlacedFootprint: D3D12_PLACED_SUBRESOURCE_FOOTPRINT,
        SubresourceIndex: u32,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct D3D12_TEXTURE_COPY_LOCATION {
        pResource: *mut c_void,
        Type: u32,
        u: D3D12_TEXTURE_COPY_LOCATION_UNION,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct D3D12_BOX {
        left: u32,
        top: u32,
        front: u32,
        right: u32,
        bottom: u32,
        back: u32,
    }

    unsafe fn create_offscreen_rt(
        device: *mut c_void,
        w: u32,
        h: u32,
        format: u32,
    ) -> *mut c_void {
        let hp = D3D12_HEAP_PROPERTIES {
            Type: D3D12_HEAP_TYPE_DEFAULT,
            CPUPageProperty: 0,
            MemoryPoolPreference: 0,
            CreationNodeMask: 1,
            VisibleNodeMask: 1,
        };
        let rd = D3D12_RESOURCE_DESC {
            Dimension: D3D12_RESOURCE_DIMENSION_TEXTURE2D,
            Alignment: 0,
            Width: w as u64,
            Height: h,
            DepthOrArraySize: 1,
            MipLevels: 1,
            Format: format,
            SampleDesc: DXGI_SAMPLE_DESC {
                Count: 1,
                Quality: 0,
            },
            Layout: D3D12_TEXTURE_LAYOUT_UNKNOWN,
            Flags: D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET,
        };
        let clear = D3D12_CLEAR_VALUE {
            Format: format,
            Value: D3D12_CLEAR_VALUE_UNION {
                Color: [0.2, 0.4, 0.6, 1.0],
            },
        };
        let create_res: unsafe extern "system" fn(
            *mut c_void,
            *const D3D12_HEAP_PROPERTIES,
            u32,
            *const D3D12_RESOURCE_DESC,
            u32,
            *const D3D12_CLEAR_VALUE,
            *const GUID,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 27));
        let mut res: *mut c_void = ptr::null_mut();
        assert_eq!(
            create_res(
                device,
                &hp,
                0,
                &rd,
                D3D12_RESOURCE_STATE_COMMON,
                &clear,
                &IID_ID3D12_RESOURCE,
                &mut res,
            ),
            0
        );
        assert!(!res.is_null());
        res
    }

    unsafe fn clear_rt_to_color(
        ov: &mut D3d12Overlay,
        rt_res: *mut c_void,
        rgba: [f32; 4],
        end_state: u32,
    ) {
        let alloc_idx = ov.begin_cmd_list().unwrap();
        let rtv_h = ov.rtv_handle(0);
        let create_rtv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const c_void,
            D3D12_CPU_DESCRIPTOR_HANDLE,
        ) = std::mem::transmute(vtable_slot(ov.device, 20));
        create_rtv(ov.device, rt_res, ptr::null(), rtv_h);
        ov.emit_barrier(rt_res, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_RENDER_TARGET);
        let clear_rtv: unsafe extern "system" fn(
            *mut c_void,
            D3D12_CPU_DESCRIPTOR_HANDLE,
            *const [f32; 4],
            u32,
            *const D3D12_RECT,
        ) = std::mem::transmute(vtable_slot(ov.cmd_list, 48));
        clear_rtv(ov.cmd_list, rtv_h, &rgba, 0, ptr::null());
        ov.emit_barrier(rt_res, D3D12_RESOURCE_STATE_RENDER_TARGET, end_state);
        let fv = ov.submit_cmd_list(alloc_idx);
        ov.wait_fence(fv);
    }

    unsafe fn readback_rt(
        ov: &mut D3d12Overlay,
        rt_res: *mut c_void,
        format: u32,
        cur_state: u32,
        w: u32,
        h: u32,
    ) -> Vec<u8> {
        let row_bytes = (w as usize) * 4;
        let row_pitch = (row_bytes + 255) & !255;
        let total = row_pitch * (h as usize);

        let hp = D3D12_HEAP_PROPERTIES {
            Type: D3D12_HEAP_TYPE_READBACK,
            CPUPageProperty: 0,
            MemoryPoolPreference: 0,
            CreationNodeMask: 1,
            VisibleNodeMask: 1,
        };
        let rd = D3D12_RESOURCE_DESC {
            Dimension: D3D12_RESOURCE_DIMENSION_BUFFER,
            Alignment: 0,
            Width: total as u64,
            Height: 1,
            DepthOrArraySize: 1,
            MipLevels: 1,
            Format: DXGI_FORMAT_UNKNOWN,
            SampleDesc: DXGI_SAMPLE_DESC {
                Count: 1,
                Quality: 0,
            },
            Layout: D3D12_TEXTURE_LAYOUT_ROW_MAJOR,
            Flags: D3D12_RESOURCE_FLAG_NONE,
        };
        let create_res: unsafe extern "system" fn(
            *mut c_void,
            *const D3D12_HEAP_PROPERTIES,
            u32,
            *const D3D12_RESOURCE_DESC,
            u32,
            *const D3D12_CLEAR_VALUE,
            *const GUID,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(ov.device, 27));
        let mut rb_buf: *mut c_void = ptr::null_mut();
        assert_eq!(
            create_res(
                ov.device,
                &hp,
                0,
                &rd,
                D3D12_RESOURCE_STATE_COPY_DEST,
                ptr::null(),
                &IID_ID3D12_RESOURCE,
                &mut rb_buf,
            ),
            0
        );

        let alloc_idx = ov.begin_cmd_list().unwrap();
        ov.emit_barrier(rt_res, cur_state, D3D12_RESOURCE_STATE_COPY_SOURCE);
        let copy_tex: unsafe extern "system" fn(
            *mut c_void,
            *const D3D12_TEXTURE_COPY_LOCATION,
            u32,
            u32,
            u32,
            *const D3D12_TEXTURE_COPY_LOCATION,
            *const D3D12_BOX,
        ) = std::mem::transmute(vtable_slot(ov.cmd_list, 16));
        let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
            pResource: rb_buf,
            Type: 1,
            u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                PlacedFootprint: D3D12_PLACED_SUBRESOURCE_FOOTPRINT {
                    Offset: 0,
                    Footprint: D3D12_SUBRESOURCE_FOOTPRINT {
                        Format: format,
                        Width: w,
                        Height: h,
                        Depth: 1,
                        RowPitch: row_pitch as u32,
                    },
                },
            },
        };
        let src_loc = D3D12_TEXTURE_COPY_LOCATION {
            pResource: rt_res,
            Type: 0,
            u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                SubresourceIndex: 0,
            },
        };
        let bx = D3D12_BOX {
            left: 0,
            top: 0,
            front: 0,
            right: w,
            bottom: h,
            back: 1,
        };
        copy_tex(ov.cmd_list, &dst_loc, 0, 0, 0, &src_loc, &bx);
        ov.emit_barrier(rt_res, D3D12_RESOURCE_STATE_COPY_SOURCE, cur_state);
        let fv = ov.submit_cmd_list(alloc_idx);
        ov.wait_fence(fv);

        let mut out = vec![0u8; row_bytes * (h as usize)];
        let ptr_rb = res_map(rb_buf).unwrap();
        for r in 0..h as usize {
            ptr::copy_nonoverlapping(
                ptr_rb.add(r * row_pitch),
                out.as_mut_ptr().add(r * row_bytes),
                row_bytes,
            );
        }
        res_unmap(rb_buf);
        com_release(rb_buf);
        out
    }

    #[test]
    fn d3d12_overlay_load_preserves_artwork_and_matches_software_pixel_for_pixel() {
        unsafe {
            let Some((device, queue)) = create_hw_device_and_queue() else {
                return;
            };
            let mut ov = D3d12Overlay::new(device as u64, queue as u64)
                .expect("D3d12Overlay::new must succeed");

            // Non-64-aligned logical size (96x80) inside 128x128 capacity texture!
            let cap_w = 128u32;
            let cap_h = 128u32;
            let log_w = 96u32;
            let log_h = 80u32;
            let rt = create_offscreen_rt(device, cap_w, cap_h, DXGI_FORMAT_R8G8B8A8_UNORM);

            // Clear RT to a non-zero Artwork background (51, 102, 153, 255) and transition to COPY_SOURCE
            // to exercise frame 2+ Skia state handoff!
            let bg_f = [51.0 / 255.0, 102.0 / 255.0, 153.0 / 255.0, 1.0];
            clear_rt_to_color(&mut ov, rt, bg_f, D3D12_RESOURCE_STATE_COPY_SOURCE);
            ov.notify_target_state(rt as u64, D3D12_RESOURCE_STATE_COPY_SOURCE);

            // Build all 4 overlay primitives: FillBatch (even-odd donut), PolylineBatch (alpha<1 once_stencil),
            // LineBatch, and PointBatch (with ring).
            let mut cmds = Vec::new();
            // Even-odd FillBatch: outer [8..44, 8..44], inner hole [16..36, 16..36], semi-transparent red
            cmds.extend_from_slice(&[CMD_FILL_BATCH, 0x80FF_2020, 2, 4]);
            for &v in &[8.0f32, 8.0, 44.0, 8.0, 44.0, 44.0, 8.0, 44.0] {
                cmds.push(v.to_bits());
            }
            cmds.push(4);
            for &v in &[16.0f32, 16.0, 36.0, 16.0, 36.0, 36.0, 16.0, 36.0] {
                cmds.push(v.to_bits());
            }
            // Semi-transparent closed PolylineBatch (exercises once_stencil so corners don't double-blend)
            cmds.extend_from_slice(&[CMD_POLYLINE_BATCH, 0x8000_FF00, 4.0f32.to_bits(), 1, 4]);
            for &v in &[54.0f32, 10.0, 86.0, 10.0, 86.0, 42.0, 54.0, 42.0] {
                cmds.push(v.to_bits());
            }
            // Horizontal white LineBatch
            cmds.extend_from_slice(&[CMD_LINE_BATCH, 0xFFFF_FFFF, 2.0f32.to_bits(), 1]);
            for &v in &[10.0f32, 64.0, 86.0, 64.0] {
                cmds.push(v.to_bits());
            }
            // Ringed PointBatch
            cmds.extend_from_slice(&[
                CMD_POINT_BATCH,
                0xFF20_E040,
                0xFFFF_FF00,
                6.0f32.to_bits(),
                2.0f32.to_bits(),
                1,
            ]);
            for &v in &[70.0f32, 64.0] {
                cmds.push(v.to_bits());
            }

            let tr = [1.0f32, 0.0, 1.0, 0.0];
            assert!(ov.draw(
                rt as u64,
                cap_w,
                cap_h,
                DXGI_FORMAT_R8G8B8A8_UNORM as i32,
                log_w,
                log_h,
                tr,
                &cmds,
            ));
            assert_eq!(ov.device_removed_reason(), 0);

            let gpu_px = readback_rt(
                &mut ov,
                rt,
                DXGI_FORMAT_R8G8B8A8_UNORM,
                D3D12_RESOURCE_STATE_COPY_SOURCE,
                log_w,
                log_h,
            );

            // Render exact same background + commands via Software overlay
            let mut sw_px = vec![0u8; (log_w * log_h * 4) as usize];
            for px in sw_px.chunks_exact_mut(4) {
                px.copy_from_slice(&[51, 102, 153, 255]);
            }
            assert!(draw_overlay_software(&mut sw_px, log_w, log_h, tr, &cmds));

            // 1. Background untouched pixel (2, 2) must preserve Artwork RGB=(51, 102, 153, 255)
            let bg_off = (2 * log_w as usize + 2) * 4;
            assert_eq!(&gpu_px[bg_off..bg_off + 4], &[51, 102, 153, 255]);
            assert_eq!(&sw_px[bg_off..bg_off + 4], &[51, 102, 153, 255]);

            // 2. Donut hole (26, 26) must also preserve Artwork background untouched!
            let hole_off = (26 * log_w as usize + 26) * 4;
            assert_eq!(&gpu_px[hole_off..hole_off + 4], &[51, 102, 153, 255]);
            assert_eq!(&sw_px[hole_off..hole_off + 4], &[51, 102, 153, 255]);

            // 3. Compare key interior pixels: fill ring (12, 12), polyline corner (54, 10),
            //    polyline edge (70, 10), line interior (30, 64), point center (70, 64), point ring (75, 64).
            for &(px, py) in &[
                (12usize, 12usize),
                (54, 10),
                (70, 10),
                (30, 64),
                (70, 64),
                (75, 64),
            ] {
                let off = (py * log_w as usize + px) * 4;
                for c in 0..4 {
                    let diff = (gpu_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                    assert!(
                        diff <= 2,
                        "D3D12 vs Software mismatch at ({px},{py}) ch {c}: gpu={:?} sw={:?}",
                        &gpu_px[off..off + 4],
                        &sw_px[off..off + 4],
                    );
                }
            }
            // Verify corner (54, 10) did NOT double-blend compared to straight edge (70, 10)
            let corner_off = (10 * log_w as usize + 54) * 4;
            let edge_off = (10 * log_w as usize + 70) * 4;
            for c in 0..4 {
                assert!(
                    (gpu_px[corner_off + c] as i32 - gpu_px[edge_off + c] as i32).abs() <= 1,
                    "once_stencil failed at polyline corner: corner={:?} edge={:?}",
                    &gpu_px[corner_off..corner_off + 4],
                    &gpu_px[edge_off..edge_off + 4]
                );
            }

            ov.wait_idle();
            com_release(rt);
            drop(ov);
            com_release(queue);
            com_release(device);
        }
    }

    #[test]
    fn d3d12_overlay_c_abi_y_flip_bgra_and_midstream_clear_stencil_parity() {
        const DXGI_FORMAT_B8G8R8A8_UNORM: u32 = 87;
        unsafe {
            let Some((device, queue)) = create_hw_device_and_queue() else {
                return;
            };
            let mut err = [0 as c_char; 256];
            let handle = crate::psd2live_overlay_create_d3d12(
                device as u64,
                queue as u64,
                err.as_mut_ptr(),
                err.len(),
            );
            assert!(!handle.is_null(), "C ABI create_d3d12 failed");

            let cap_w = 128u32;
            let cap_h = 64u32;
            let log_w = 80u32;
            let log_h = 60u32;
            let rt = create_offscreen_rt(device, cap_w, cap_h, DXGI_FORMAT_B8G8R8A8_UNORM);

            // Clear RT via a temporary helper overlay (same queue) to BGRA equivalent of RGBA=(30, 60, 90, 255)
            let mut helper = D3d12Overlay::new(device as u64, queue as u64).unwrap();
            clear_rt_to_color(
                &mut helper,
                rt,
                [30.0 / 255.0, 60.0 / 255.0, 90.0 / 255.0, 1.0],
                D3D12_RESOURCE_STATE_COMMON,
            );

            // Viewport transform with negative Y (exact PSD2Live canvas convention)
            let tr = [2.0f32, 10.0, -2.0, 56.0];
            // Mid-stream ClearStencil sequence: Polyline -> FillBatch -> Polyline
            let mut cmds = Vec::new();
            cmds.extend_from_slice(&[CMD_POLYLINE_BATCH, 0x80FF_0000, 4.0f32.to_bits(), 0, 3]);
            for &v in &[2.0f32, 4.0, 14.0, 4.0, 14.0, 16.0] {
                cmds.push(v.to_bits());
            }
            cmds.extend_from_slice(&[CMD_FILL_BATCH, 0x8000_FF00, 2, 4]);
            for &v in &[18.0f32, 4.0, 32.0, 4.0, 32.0, 22.0, 18.0, 22.0] {
                cmds.push(v.to_bits());
            }
            cmds.push(4);
            for &v in &[22.0f32, 8.0, 28.0, 8.0, 28.0, 18.0, 22.0, 18.0] {
                cmds.push(v.to_bits());
            }
            cmds.extend_from_slice(&[CMD_POLYLINE_BATCH, 0x8000_00FF, 3.0f32.to_bits(), 1, 3]);
            for &v in &[2.0f32, 22.0, 12.0, 22.0, 7.0, 26.0] {
                cmds.push(v.to_bits());
            }

            assert!(crate::psd2live_overlay_draw(
                handle,
                rt as u64,
                cap_w,
                cap_h,
                DXGI_FORMAT_B8G8R8A8_UNORM as i32,
                log_w,
                log_h,
                tr.as_ptr(),
                cmds.as_ptr(),
                cmds.len(),
            ));

            // Readback BGRA and convert to RGBA to compare with Software
            let bgra = readback_rt(
                &mut helper,
                rt,
                DXGI_FORMAT_B8G8R8A8_UNORM,
                D3D12_RESOURCE_STATE_COMMON,
                log_w,
                log_h,
            );
            let mut gpu_rgba = bgra.clone();
            for px in gpu_rgba.chunks_exact_mut(4) {
                px.swap(0, 2);
            }

            let mut sw_rgba = vec![0u8; (log_w * log_h * 4) as usize];
            for px in sw_rgba.chunks_exact_mut(4) {
                px.copy_from_slice(&[30, 60, 90, 255]);
            }
            assert!(draw_overlay_software(&mut sw_rgba, log_w, log_h, tr, &cmds));

            // Check background (1,1), first polyline interior (26, 48), fill ring (48, 44), fill hole (60, 30)
            for &(px, py) in &[(1usize, 1usize), (26, 48), (48, 44), (60, 30)] {
                let off = (py * log_w as usize + px) * 4;
                for c in 0..4 {
                    let diff = (gpu_rgba[off + c] as i32 - sw_rgba[off + c] as i32).abs();
                    assert!(
                        diff <= 2,
                        "D3D12 BGRA/y-flip mismatch at ({px},{py}) ch {c}: gpu={:?} sw={:?}",
                        &gpu_rgba[off..off + 4],
                        &sw_rgba[off..off + 4],
                    );
                }
            }

            crate::psd2live_overlay_destroy(handle);
            helper.wait_idle();
            com_release(rt);
            drop(helper);
            com_release(queue);
            com_release(device);
        }
    }
}
