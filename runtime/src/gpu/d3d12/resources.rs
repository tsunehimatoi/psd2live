//! Direct3D 12 device initialization, descriptor heaps, pipeline state cache, and resource pools.
//!
//! Manages lifetime-safe GPU allocation, slab sub-allocation, deferred fence retirement, and targets.

use super::*;
use crate::gpu::{
    FILTER_ANISO_16X, FILTER_ANISO_4X, FILTER_ANISO_8X, FILTER_NEAREST, FILTER_TRILINEAR,
};
#[cfg(not(p2l_precompiled_d3d12_shaders))]
use std::ffi::{c_char, CStr};

impl D3d12Backend {
    pub fn new(d3d12_device: u64, d3d12_queue: u64) -> Result<Self, String> {
        if d3d12_device == 0 || d3d12_queue == 0 {
            return Err("Direct3D 12 device or command queue pointer is null".to_string());
        }
        unsafe {
            let device = d3d12_device as *mut c_void;
            let queue = d3d12_queue as *mut c_void;
            com_add_ref(device);
            com_add_ref(queue);

            let adapter_name = Self::query_adapter_name(device);

            #[cfg(p2l_precompiled_d3d12_shaders)]
            let (vs_mesh, ps_mesh, vs_full, ps_comp, ps_down) = (
                include_bytes!(concat!(env!("OUT_DIR"), "/p2l_mesh_vs.dxbc")).to_vec(),
                include_bytes!(concat!(env!("OUT_DIR"), "/p2l_mesh_fs.dxbc")).to_vec(),
                include_bytes!(concat!(env!("OUT_DIR"), "/p2l_fullscreen_vs.dxbc")).to_vec(),
                include_bytes!(concat!(env!("OUT_DIR"), "/p2l_composite_fs.dxbc")).to_vec(),
                include_bytes!(concat!(env!("OUT_DIR"), "/p2l_downsample_fs.dxbc")).to_vec(),
            );

            #[cfg(not(p2l_precompiled_d3d12_shaders))]
            let (vs_mesh, ps_mesh, vs_full, ps_comp, ps_down) = {
                struct LibGuard(*mut c_void);
                impl Drop for LibGuard {
                    fn drop(&mut self) {
                        if !self.0.is_null() {
                            unsafe {
                                FreeLibrary(self.0);
                            }
                        }
                    }
                }

                // Compile HLSL shaders via inbox `d3dcompiler_47.dll`.
                let d3dc = LoadLibraryExA(c"d3dcompiler_47.dll".as_ptr(), std::ptr::null_mut(), LOAD_LIBRARY_SEARCH_SYSTEM32);
                if d3dc.is_null() {
                    com_release(queue);
                    com_release(device);
                    return Err("d3dcompiler_47.dll unavailable on this Windows system".to_string());
                }
                let _d3dc_guard = LibGuard(d3dc);
                let compile_ptr = GetProcAddress(d3dc, c"D3DCompile".as_ptr());
                if compile_ptr.is_null() {
                    com_release(queue);
                    com_release(device);
                    return Err("D3DCompile entry point missing in d3dcompiler_47.dll".to_string());
                }
                type D3DCompileFn = unsafe extern "system" fn(
                    pSrcData: *const c_void,
                    SrcDataSize: usize,
                    pSourceName: *const c_char,
                    pDefines: *const c_void,
                    pInclude: *const c_void,
                    pEntrypoint: *const c_char,
                    pTarget: *const c_char,
                    Flags1: u32,
                    Flags2: u32,
                    ppCode: *mut *mut c_void,
                    ppErrorMsgs: *mut *mut c_void,
                ) -> HRESULT;
                let d3d_compile: D3DCompileFn = std::mem::transmute(compile_ptr);

                let compile_hlsl = |entry: &CStr, target_profile: &CStr| -> Result<Vec<u8>, String> {
                    let mut code_blob: *mut c_void = ptr::null_mut();
                    let mut err_blob: *mut c_void = ptr::null_mut();
                    let hr = d3d_compile(
                        HLSL_SOURCE.as_ptr() as *const c_void,
                        HLSL_SOURCE.len(),
                        c"p2l_d3d12.hlsl".as_ptr(),
                        ptr::null(),
                        ptr::null(),
                        entry.as_ptr(),
                        target_profile.as_ptr(),
                        1 << 15, // D3DCOMPILE_OPTIMIZATION_LEVEL3
                        0,
                        &mut code_blob,
                        &mut err_blob,
                    );
                    if hr < 0 || code_blob.is_null() {
                        if !code_blob.is_null() {
                            com_release(code_blob);
                        }
                        let msg = if !err_blob.is_null() {
                            let (p, n) = blob_bytes(err_blob);
                            let s = if !p.is_null() && n > 0 {
                                String::from_utf8_lossy(std::slice::from_raw_parts(p as *const u8, n))
                                    .into_owned()
                            } else {
                                format!("HRESULT 0x{:08x}", hr as u32)
                            };
                            com_release(err_blob);
                            s
                        } else {
                            format!("HRESULT 0x{:08x}", hr as u32)
                        };
                        return Err(format!("HLSL compile failed ({:?}): {}", entry, msg));
                    }
                    if !err_blob.is_null() {
                        com_release(err_blob);
                    }
                    let (p, n) = blob_bytes(code_blob);
                    if p.is_null() || n == 0 {
                        com_release(code_blob);
                        return Err(format!("HLSL compile returned empty bytecode ({:?})", entry));
                    }
                    let vec = std::slice::from_raw_parts(p as *const u8, n).to_vec();
                    com_release(code_blob);
                    Ok(vec)
                };

                let compiled: Result<_, String> = (|| {
                    Ok((
                        compile_hlsl(c"p2l_mesh_vs", c"vs_5_0")?,
                        compile_hlsl(c"p2l_mesh_fs", c"ps_5_0")?,
                        compile_hlsl(c"p2l_fullscreen_vs", c"vs_5_0")?,
                        compile_hlsl(c"p2l_composite_fs", c"ps_5_0")?,
                        compile_hlsl(c"p2l_downsample_fs", c"ps_5_0")?,
                    ))
                })();
                drop(_d3dc_guard);
                match compiled {
                    Ok(shaders) => shaders,
                    Err(e) => {
                        com_release(queue);
                        com_release(device);
                        return Err(e);
                    }
                }
            };

            // Create Root Signature: [0] CBV(b0), [1] Table(SRV t0..t2), [2] Table(Sampler s0), StaticSampler(s1 linear).
            let srv_range = D3D12_DESCRIPTOR_RANGE {
                RangeType: 0, // SRV
                NumDescriptors: 3,
                BaseShaderRegister: 0,
                RegisterSpace: 0,
                OffsetInDescriptorsFromTableStart: 0xffffffff,
            };
            let samp_range = D3D12_DESCRIPTOR_RANGE {
                RangeType: 3, // SAMPLER
                NumDescriptors: 1,
                BaseShaderRegister: 0,
                RegisterSpace: 0,
                OffsetInDescriptorsFromTableStart: 0xffffffff,
            };
            let params = [
                D3D12_ROOT_PARAMETER {
                    ParameterType: 2, // CBV
                    u: D3D12_ROOT_PARAMETER_UNION {
                        Descriptor: D3D12_ROOT_DESCRIPTOR {
                            ShaderRegister: 0,
                            RegisterSpace: 0,
                        },
                    },
                    ShaderVisibility: 0, // ALL
                },
                D3D12_ROOT_PARAMETER {
                    ParameterType: 0, // TABLE
                    u: D3D12_ROOT_PARAMETER_UNION {
                        DescriptorTable: D3D12_ROOT_DESCRIPTOR_TABLE {
                            NumDescriptorRanges: 1,
                            pDescriptorRanges: &srv_range,
                        },
                    },
                    ShaderVisibility: 5, // PIXEL
                },
                D3D12_ROOT_PARAMETER {
                    ParameterType: 0, // TABLE
                    u: D3D12_ROOT_PARAMETER_UNION {
                        DescriptorTable: D3D12_ROOT_DESCRIPTOR_TABLE {
                            NumDescriptorRanges: 1,
                            pDescriptorRanges: &samp_range,
                        },
                    },
                    ShaderVisibility: 5, // PIXEL
                },
            ];
            let static_samp = D3D12_STATIC_SAMPLER_DESC {
                Filter: 0x15, // D3D12_FILTER_MIN_MAG_MIP_LINEAR
                AddressU: 3,  // CLAMP
                AddressV: 3,
                AddressW: 3,
                MipLODBias: 0.0,
                MaxAnisotropy: 1,
                ComparisonFunc: 1,
                BorderColor: 0,
                MinLOD: 0.0,
                MaxLOD: 3.402823466e+38,
                ShaderRegister: 1, // s1
                RegisterSpace: 0,
                ShaderVisibility: 5, // PIXEL
            };
            let rs_desc = D3D12_ROOT_SIGNATURE_DESC {
                NumParameters: params.len() as u32,
                pParameters: params.as_ptr(),
                NumStaticSamplers: 1,
                pStaticSamplers: &static_samp,
                Flags: 0x1, // ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT
            };
            let mut rs_blob: *mut c_void = ptr::null_mut();
            let mut rs_err: *mut c_void = ptr::null_mut();
            let hr = D3D12SerializeRootSignature(&rs_desc, 1, &mut rs_blob, &mut rs_err);
            if !rs_err.is_null() {
                com_release(rs_err);
            }
            if hr < 0 || rs_blob.is_null() {
                com_release(queue);
                com_release(device);
                return Err(format!(
                    "D3D12SerializeRootSignature failed: 0x{:08x}",
                    hr as u32
                ));
            }
            let (rs_ptr, rs_len) = blob_bytes(rs_blob);
            let create_rs: unsafe extern "system" fn(
                *mut c_void,
                u32,
                *const c_void,
                usize,
                *const GUID,
                *mut *mut c_void,
            ) -> HRESULT = std::mem::transmute(vtable_slot(device, 16));
            let mut root_sig: *mut c_void = ptr::null_mut();
            let hr = create_rs(
                device,
                0,
                rs_ptr,
                rs_len,
                &IID_ID3D12_ROOT_SIGNATURE,
                &mut root_sig,
            );
            com_release(rs_blob);
            if hr < 0 || root_sig.is_null() {
                com_release(queue);
                com_release(device);
                return Err(format!("CreateRootSignature failed: 0x{:08x}", hr as u32));
            }

            // Create Fence + Event + initial CommandAllocator + GraphicsCommandList.
            let create_fence: unsafe extern "system" fn(
                *mut c_void,
                u64,
                u32,
                *const GUID,
                *mut *mut c_void,
            ) -> HRESULT = std::mem::transmute(vtable_slot(device, 36));
            let mut fence: *mut c_void = ptr::null_mut();
            if create_fence(device, 0, 0, &IID_ID3D12_FENCE, &mut fence) < 0 || fence.is_null() {
                com_release(root_sig);
                com_release(queue);
                com_release(device);
                return Err("D3D12 CreateFence failed".to_string());
            }
            let fence_event = CreateEventA(ptr::null_mut(), 0, 0, ptr::null());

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
            // Close immediately so every frame/upload starts with Reset(alloc, null).
            let close_cl: unsafe extern "system" fn(*mut c_void) -> HRESULT =
                std::mem::transmute(vtable_slot(cmd_list, 9));
            let _ = close_cl(cmd_list);

            // Descriptor heaps
            let make_heap = |ty: u32, num: u32, flags: u32| -> Result<*mut c_void, String> {
                let create_heap: unsafe extern "system" fn(
                    *mut c_void,
                    *const D3D12_DESCRIPTOR_HEAP_DESC,
                    *const GUID,
                    *mut *mut c_void,
                ) -> HRESULT = std::mem::transmute(vtable_slot(device, 14));
                let desc = D3D12_DESCRIPTOR_HEAP_DESC {
                    Type: ty,
                    NumDescriptors: num,
                    Flags: flags,
                    NodeMask: 0,
                };
                let mut h: *mut c_void = ptr::null_mut();
                let hr = create_heap(device, &desc, &IID_ID3D12_DESCRIPTOR_HEAP, &mut h);
                if hr < 0 || h.is_null() {
                    Err(format!("CreateDescriptorHeap({ty}) failed: 0x{:08x}", hr as u32))
                } else {
                    Ok(h)
                }
            };
            let get_inc: unsafe extern "system" fn(*mut c_void, u32) -> u32 =
                std::mem::transmute(vtable_slot(device, 15));
            let cpu_srv_heap = make_heap(
                D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,
                MAX_CPU_SRVS,
                D3D12_DESCRIPTOR_HEAP_FLAG_NONE,
            )?;
            let gpu_srv_heap = make_heap(
                D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,
                RING_SRV_COUNT,
                D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE,
            )?;
            let sampler_heap = make_heap(
                D3D12_DESCRIPTOR_HEAP_TYPE_SAMPLER,
                8,
                D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE,
            )?;
            let rtv_heap = make_heap(
                D3D12_DESCRIPTOR_HEAP_TYPE_RTV,
                MAX_RTVS,
                D3D12_DESCRIPTOR_HEAP_FLAG_NONE,
            )?;
            let dsv_heap = make_heap(
                D3D12_DESCRIPTOR_HEAP_TYPE_DSV,
                MAX_DSVS,
                D3D12_DESCRIPTOR_HEAP_FLAG_NONE,
            )?;

            let srv_inc = get_inc(device, D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV) as usize;
            let sampler_inc = get_inc(device, D3D12_DESCRIPTOR_HEAP_TYPE_SAMPLER) as usize;
            let rtv_inc = get_inc(device, D3D12_DESCRIPTOR_HEAP_TYPE_RTV) as usize;
            let dsv_inc = get_inc(device, D3D12_DESCRIPTOR_HEAP_TYPE_DSV) as usize;

            // Populate 6 samplers in `sampler_heap`:
            // 0: Nearest, 1: Bilinear (no mip), 2: Trilinear, 3: Aniso 4x, 4: Aniso 8x, 5: Aniso 16x
            let create_sampler: unsafe extern "system" fn(
                *mut c_void,
                *const D3D12_SAMPLER_DESC,
                D3D12_CPU_DESCRIPTOR_HANDLE,
            ) = std::mem::transmute(vtable_slot(device, 22));
            let samp_start = heap_cpu_start(sampler_heap);
            let sampler_cfgs: [(u32, f32, u32); 6] = [
                (0x00, 0.0, 1),            // MIN_MAG_MIP_POINT, max_lod 0
                (0x14, 0.0, 1),            // MIN_MAG_LINEAR_MIP_POINT, max_lod 0
                (0x15, 3.402823e38, 1),    // MIN_MAG_MIP_LINEAR
                (0x55, 3.402823e38, 4),    // ANISOTROPIC 4x
                (0x55, 3.402823e38, 8),    // ANISOTROPIC 8x
                (0x55, 3.402823e38, 16),   // ANISOTROPIC 16x
            ];
            for (i, &(filter, max_lod, aniso)) in sampler_cfgs.iter().enumerate() {
                let sd = D3D12_SAMPLER_DESC {
                    Filter: filter,
                    AddressU: 3, // CLAMP
                    AddressV: 3,
                    AddressW: 3,
                    MipLODBias: 0.0,
                    MaxAnisotropy: aniso,
                    ComparisonFunc: 1,
                    BorderColor: [0.0; 4],
                    MinLOD: 0.0,
                    MaxLOD: max_lod,
                };
                create_sampler(
                    device,
                    &sd,
                    D3D12_CPU_DESCRIPTOR_HANDLE {
                        ptr: samp_start.ptr + i * sampler_inc,
                    },
                );
            }

            let mut backend = Self {
                device,
                queue,
                adapter_name,
                fence,
                fence_event,
                next_fence_val: 1,
                recording_cmd_list: false,
                cmd_list,
                allocators: vec![(0, alloc0)],
                frame_fences: VecDeque::new(),
                root_sig,
                vs_mesh,
                ps_mesh,
                vs_full,
                ps_comp,
                ps_down,
                psos: HashMap::new(),
                cpu_srv_heap,
                gpu_srv_heap,
                sampler_heap,
                rtv_heap,
                dsv_heap,
                srv_inc,
                sampler_inc,
                rtv_inc,
                dsv_inc,
                ring_srv_cursor: 0,
                current_cmd_srv_used: 0,
                ring_in_flight: VecDeque::new(),
                ring_in_flight_slots: 0,
                free_cpu_srvs: Vec::new(),
                next_cpu_srv: 0,
                free_rtvs: Vec::new(),
                next_rtv: 0,
                free_dsvs: Vec::new(),
                next_dsv: 0,
                dummy_tex: ptr::null_mut(),
                dummy_srv_slot: 0,
                next_tex_id: 1,
                textures: HashMap::new(),
                meshes: HashMap::new(),
                mesh_slabs: Vec::new(),
                free_mesh_buckets: std::array::from_fn(|_| Vec::new()),
                retired_mesh_allocs: Vec::new(),
                layers: Vec::new(),
                mask_offscreen: None,
                snapshot_res: ptr::null_mut(),
                snapshot_state: D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                snapshot_srv_slot: None,
                snapshot_w: 0,
                snapshot_h: 0,
                upload_pages: Vec::new(),
                active_upload: None,
                retired: Vec::new(),
                retired_cpu_srvs: Vec::new(),
                retired_rtvs: Vec::new(),
                retired_dsvs: Vec::new(),
            };

            // Allocate and zero-initialize dummy 1x1 SRV texture in PIXEL_SHADER_RESOURCE state.
            let dummy = backend
                .create_committed_tex2d(
                    1,
                    1,
                    1,
                    1,
                    DXGI_FORMAT_B8G8R8A8_UNORM,
                    D3D12_RESOURCE_FLAG_NONE,
                    D3D12_RESOURCE_STATE_COPY_DEST,
                    None,
                )
                .ok_or_else(|| "Failed to create dummy D3D12 texture".to_string())?;
            if let (Some((up_res, up_ptr, _, up_off)), Some(init_alloc)) =
                (backend.alloc_upload_raw(256, 512), backend.begin_cmd_list())
            {
                ptr::write_bytes(up_ptr, 0, 256);
                let copy_tex: unsafe extern "system" fn(
                    *mut c_void,
                    *const D3D12_TEXTURE_COPY_LOCATION,
                    u32,
                    u32,
                    u32,
                    *const D3D12_TEXTURE_COPY_LOCATION,
                    *const D3D12_BOX,
                ) = std::mem::transmute(vtable_slot(backend.cmd_list, 16));
                let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                    pResource: dummy,
                    Type: 0,
                    u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                        SubresourceIndex: 0,
                    },
                };
                let src_loc = D3D12_TEXTURE_COPY_LOCATION {
                    pResource: up_res,
                    Type: 1,
                    u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                        PlacedFootprint: D3D12_PLACED_SUBRESOURCE_FOOTPRINT {
                            Offset: up_off as u64,
                            Footprint: D3D12_SUBRESOURCE_FOOTPRINT {
                                Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                                Width: 1,
                                Height: 1,
                                Depth: 1,
                                RowPitch: 256,
                            },
                        },
                    },
                };
                copy_tex(backend.cmd_list, &dst_loc, 0, 0, 0, &src_loc, ptr::null());
                backend.emit_barrier(
                    dummy,
                    D3D12_RESOURCE_STATE_COPY_DEST,
                    D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                );
                let _ = backend.submit_cmd_list(init_alloc);
            }
            let dummy_slot = backend.alloc_cpu_srv(dummy, DXGI_FORMAT_B8G8R8A8_UNORM, 1);
            backend.dummy_tex = dummy;
            backend.dummy_srv_slot = dummy_slot;

            let removed = backend.device_removed_reason();
            if removed != 0 {
                return Err(format!(
                    "D3D12 device removed during initialization: 0x{:08x}",
                    removed as u32
                ));
            }

            Ok(backend)
        }
    }

    unsafe fn query_adapter_name(device: *mut c_void) -> CString {
        let mut luid = LUID::default();
        let get_luid: unsafe extern "system" fn(*mut c_void, *mut LUID) -> *mut LUID =
            std::mem::transmute(vtable_slot(device, 43));
        get_luid(device, &mut luid);

        let mut factory: *mut c_void = ptr::null_mut();
        if CreateDXGIFactory1(&IID_IDXGIFACTORY4, &mut factory) == 0 && !factory.is_null() {
            // IDXGIFactory4::EnumAdapterByLuid is vtable slot 26.
            let enum_luid: unsafe extern "system" fn(
                *mut c_void,
                LUID,
                *const GUID,
                *mut *mut c_void,
            ) -> HRESULT = std::mem::transmute(vtable_slot(factory, 26));
            let mut adapter: *mut c_void = ptr::null_mut();
            if enum_luid(factory, luid, &IID_IDXGIADAPTER1, &mut adapter) == 0
                && !adapter.is_null()
            {
                // IDXGIAdapter1::GetDesc1 is vtable slot 10.
                let get_desc1: unsafe extern "system" fn(
                    *mut c_void,
                    *mut DXGI_ADAPTER_DESC1,
                ) -> HRESULT = std::mem::transmute(vtable_slot(adapter, 10));
                let mut desc: DXGI_ADAPTER_DESC1 = std::mem::zeroed();
                if get_desc1(adapter, &mut desc) == 0 {
                    let len = desc
                        .Description
                        .iter()
                        .position(|&c| c == 0)
                        .unwrap_or(desc.Description.len());
                    let name = String::from_utf16_lossy(&desc.Description[..len])
                        .trim()
                        .replace('\0', "");
                    com_release(adapter);
                    com_release(factory);
                    if !name.is_empty() {
                        return CString::new(name).unwrap();
                    }
                } else {
                    com_release(adapter);
                }
            }
            com_release(factory);
        }
        CString::new("Direct3D 12 GPU").unwrap()
    }

    #[inline]
    pub(super) unsafe fn device_removed_reason(&self) -> HRESULT {
        let f: unsafe extern "system" fn(*mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(self.device, 37));
        f(self.device)
    }

    #[inline]
    pub(super) unsafe fn is_device_removed(&self) -> bool {
        self.device_removed_reason() != 0
    }

    pub(super) unsafe fn fence_completed(&self) -> u64 {
        let f: unsafe extern "system" fn(*mut c_void) -> u64 =
            std::mem::transmute(vtable_slot(self.fence, 8));
        f(self.fence)
    }

    pub(super) unsafe fn signal_queue(&mut self) -> u64 {
        let val = self.next_fence_val;
        self.next_fence_val += 1;
        let sig: unsafe extern "system" fn(*mut c_void, *mut c_void, u64) -> HRESULT =
            std::mem::transmute(vtable_slot(self.queue, 14));
        if sig(self.queue, self.fence, val) < 0 {
            return self.fence_completed();
        }
        val
    }

    pub(super) unsafe fn wait_fence(&self, val: u64) {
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
            WaitForSingleObject(self.fence_event, 500);
        }
    }

    pub(super) unsafe fn wait_idle(&mut self) {
        if self.is_device_removed() {
            return;
        }
        let v = self.signal_queue();
        self.wait_fence(v);
    }

    #[inline]
    pub(super) fn pending_retire_fence(&self) -> u64 {
        if self.recording_cmd_list {
            self.next_fence_val
        } else {
            self.next_fence_val.saturating_sub(1)
        }
    }

    pub(super) unsafe fn reclaim_completed(&mut self) {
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
        let mut mi = 0;
        while mi < self.retired_mesh_allocs.len() {
            if self.retired_mesh_allocs[mi].0 <= done {
                let (_, alloc) = self.retired_mesh_allocs.swap_remove(mi);
                match alloc {
                    MeshAlloc::None => {}
                    MeshAlloc::Slab { bucket, .. } => {
                        if (bucket as usize) < MESH_BUCKET_COUNT {
                            self.free_mesh_buckets[bucket as usize].push(alloc);
                        }
                    }
                    MeshAlloc::Dedicated { resource, .. } => {
                        res_unmap(resource);
                        com_release(resource);
                    }
                }
            } else {
                mi += 1;
            }
        }
        let mut si = 0;
        while si < self.retired_cpu_srvs.len() {
            if self.retired_cpu_srvs[si].0 <= done {
                let (_, slot) = self.retired_cpu_srvs.swap_remove(si);
                self.free_cpu_srvs.push(slot);
            } else {
                si += 1;
            }
        }
        let mut ri = 0;
        while ri < self.retired_rtvs.len() {
            if self.retired_rtvs[ri].0 <= done {
                let (_, slot) = self.retired_rtvs.swap_remove(ri);
                self.free_rtvs.push(slot);
            } else {
                ri += 1;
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
        while let Some(&(fv, count)) = self.ring_in_flight.front() {
            if fv <= done {
                self.ring_in_flight.pop_front();
                self.ring_in_flight_slots = self.ring_in_flight_slots.saturating_sub(count);
            } else {
                break;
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

    #[inline]
    pub(super) unsafe fn retire_resource_at(&mut self, res: *mut c_void, fv: u64) {
        if !res.is_null() {
            self.retired.push((fv, res));
        }
    }

    #[inline]
    pub(super) fn retire_cpu_srv_at(&mut self, slot: u32, fv: u64) {
        self.retired_cpu_srvs.push((fv, slot));
    }

    #[inline]
    pub(super) fn retire_rtv_at(&mut self, slot: u32, fv: u64) {
        self.retired_rtvs.push((fv, slot));
    }

    #[inline]
    pub(super) fn retire_dsv_at(&mut self, slot: u32, fv: u64) {
        self.retired_dsvs.push((fv, slot));
    }

    pub(super) unsafe fn alloc_mesh_slice(&mut self, byte_len: usize) -> Option<MeshAlloc> {
        let needed = byte_len.max(1 << MESH_MIN_BUCKET_SHIFT);
        if needed <= (1usize << MESH_MAX_BUCKET_SHIFT) {
            let cap = needed.next_power_of_two();
            let bucket = (cap.trailing_zeros() - MESH_MIN_BUCKET_SHIFT) as usize;
            if let Some(reused) = self.free_mesh_buckets[bucket].pop() {
                return Some(reused);
            }
            for slab in &mut self.mesh_slabs {
                let aligned = (slab.used + 63) & !63;
                if aligned + cap <= slab.cap {
                    slab.used = aligned + cap;
                    return Some(MeshAlloc::Slab {
                        bucket: bucket as u8,
                        cpu_ptr: slab.cpu_ptr.add(aligned),
                        gpu_va: slab.gpu_va + aligned as u64,
                        cap: cap as u32,
                    });
                }
            }
            let page_cap = MESH_SLAB_PAGE_BYTES.max(cap);
            let res = self.create_committed_buffer(page_cap as u64, D3D12_HEAP_TYPE_UPLOAD)?;
            let Some(cpu_ptr) = res_map(res) else {
                com_release(res);
                return None;
            };
            let gpu_va = res_gpu_va(res);
            self.mesh_slabs.push(MeshSlabPage {
                resource: res,
                cpu_ptr,
                gpu_va,
                cap: page_cap,
                used: cap,
            });
            Some(MeshAlloc::Slab {
                bucket: bucket as u8,
                cpu_ptr,
                gpu_va,
                cap: cap as u32,
            })
        } else {
            let cap = (needed + 255) & !255;
            let res = self.create_committed_buffer(cap as u64, D3D12_HEAP_TYPE_UPLOAD)?;
            let Some(cpu_ptr) = res_map(res) else {
                com_release(res);
                return None;
            };
            let gpu_va = res_gpu_va(res);
            Some(MeshAlloc::Dedicated {
                resource: res,
                cpu_ptr,
                gpu_va,
                cap: cap as u32,
            })
        }
    }

    #[inline]
    pub(super) fn retire_mesh_alloc(&mut self, alloc: MeshAlloc, last_draw_fence: u64) {
        if alloc.is_some() {
            let fv = self.pending_retire_fence().max(last_draw_fence);
            self.retired_mesh_allocs.push((fv, alloc));
        }
    }


    pub(super) unsafe fn alloc_upload_raw(
        &mut self,
        size: usize,
        align: usize,
    ) -> Option<(*mut c_void, *mut u8, u64, usize)> {
        let size = size.max(16);
        let mask = align.max(1) - 1;
        if let Some(idx) = self.active_upload {
            let p = &mut self.upload_pages[idx];
            let off = (p.used + mask) & !mask;
            if off + size <= p.cap {
                p.used = off + size;
                return Some((p.resource, p.cpu_ptr.add(off), p.gpu_va + off as u64, off));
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
                    return Some((p.resource, p.cpu_ptr.add(off), p.gpu_va + off as u64, off));
                }
            }
        }
        let cap = ((size + mask) & !mask).max(4 * 1024 * 1024);
        let res = self.create_committed_buffer(cap as u64, D3D12_HEAP_TYPE_UPLOAD)?;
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
        Some((res, cpu_ptr, gpu_va, 0))
    }

    pub(super) unsafe fn upload_cbv<T: Copy>(&mut self, val: &T) -> Option<u64> {
        let bytes = std::mem::size_of::<T>();
        let (_, dst, va, _) = self.alloc_upload_raw(bytes, 256)?;
        ptr::copy_nonoverlapping(val as *const T as *const u8, dst, bytes);
        Some(va)
    }

    pub(super) unsafe fn upload_slice(&mut self, data: &[u8], align: usize) -> Option<u64> {
        let (_, dst, va, _) = self.alloc_upload_raw(data.len(), align)?;
        if !data.is_empty() {
            ptr::copy_nonoverlapping(data.as_ptr(), dst, data.len());
        }
        Some(va)
    }

    pub(super) unsafe fn create_committed_buffer(
        &self,
        byte_len: u64,
        heap_type: u32,
    ) -> Option<*mut c_void> {
        let hp = D3D12_HEAP_PROPERTIES {
            Type: heap_type,
            CPUPageProperty: 0,
            MemoryPoolPreference: 0,
            CreationNodeMask: 1,
            VisibleNodeMask: 1,
        };
        let rd = D3D12_RESOURCE_DESC {
            Dimension: D3D12_RESOURCE_DIMENSION_BUFFER,
            Alignment: 0,
            Width: byte_len.max(256),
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
        let init_state = if heap_type == D3D12_HEAP_TYPE_READBACK {
            D3D12_RESOURCE_STATE_COPY_DEST
        } else {
            D3D12_RESOURCE_STATE_GENERIC_READ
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
        let mut out: *mut c_void = ptr::null_mut();
        if create_res(
            self.device,
            &hp,
            0,
            &rd,
            init_state,
            ptr::null(),
            &IID_ID3D12_RESOURCE,
            &mut out,
        ) == 0
            && !out.is_null()
        {
            Some(out)
        } else {
            None
        }
    }

    pub(super) unsafe fn create_committed_tex2d(
        &self,
        width: u32,
        height: u32,
        mip_levels: u16,
        samples: u32,
        format: u32,
        flags: u32,
        init_state: u32,
        clear: Option<D3D12_CLEAR_VALUE>,
    ) -> Option<*mut c_void> {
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
            Width: width.max(1) as u64,
            Height: height.max(1),
            DepthOrArraySize: 1,
            MipLevels: mip_levels.max(1),
            Format: format,
            SampleDesc: DXGI_SAMPLE_DESC {
                Count: samples.max(1),
                Quality: 0,
            },
            Layout: D3D12_TEXTURE_LAYOUT_UNKNOWN,
            Flags: flags,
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
        let mut out: *mut c_void = ptr::null_mut();
        let clear_ptr = clear.as_ref().map_or(ptr::null(), |c| c as *const _);
        if create_res(
            self.device,
            &hp,
            0,
            &rd,
            init_state,
            clear_ptr,
            &IID_ID3D12_RESOURCE,
            &mut out,
        ) == 0
            && !out.is_null()
        {
            Some(out)
        } else {
            None
        }
    }

    pub(super) unsafe fn supports_msaa(&self, format: u32, samples: u32) -> bool {
        let check_f: unsafe extern "system" fn(
            *mut c_void,
            u32,
            *mut c_void,
            u32,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 13));
        let mut data = D3D12_FEATURE_DATA_MULTISAMPLE_QUALITY_LEVELS {
            Format: format,
            SampleCount: samples,
            Flags: 0,
            NumQualityLevels: 0,
        };
        // D3D12_FEATURE_MULTISAMPLE_QUALITY_LEVELS = 4 (1 was D3D12_FEATURE_ARCHITECTURE!)
        check_f(
            self.device,
            4,
            &mut data as *mut _ as *mut c_void,
            std::mem::size_of::<D3D12_FEATURE_DATA_MULTISAMPLE_QUALITY_LEVELS>() as u32,
        ) == 0
            && data.NumQualityLevels > 0
    }

    pub(super) unsafe fn alloc_cpu_srv(&mut self, res: *mut c_void, format: u32, mips: u32) -> u32 {
        let slot = self.free_cpu_srvs.pop().unwrap_or_else(|| {
            let s = self.next_cpu_srv;
            self.next_cpu_srv = (self.next_cpu_srv + 1).min(MAX_CPU_SRVS - 1);
            s
        });
        let create_srv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const D3D12_SHADER_RESOURCE_VIEW_DESC,
            D3D12_CPU_DESCRIPTOR_HANDLE,
        ) = std::mem::transmute(vtable_slot(self.device, 18));
        let desc = D3D12_SHADER_RESOURCE_VIEW_DESC {
            Format: format,
            ViewDimension: 4, // TEXTURE2D
            Shader4ComponentMapping: 5768,
            u: D3D12_SHADER_RESOURCE_VIEW_DESC_UNION {
                Tex2D: D3D12_TEX2D_SRV {
                    MostDetailedMip: 0,
                    MipLevels: mips.max(1),
                    PlaneSlice: 0,
                    ResourceMinLODClamp: 0.0,
                },
            },
        };
        let base = heap_cpu_start(self.cpu_srv_heap);
        create_srv(
            self.device,
            res,
            &desc,
            D3D12_CPU_DESCRIPTOR_HANDLE {
                ptr: base.ptr + (slot as usize) * self.srv_inc,
            },
        );
        slot
    }

    pub(super) unsafe fn alloc_rtv(&mut self, res: *mut c_void) -> u32 {
        let slot = self.free_rtvs.pop().unwrap_or_else(|| {
            let s = self.next_rtv;
            self.next_rtv = (self.next_rtv + 1).min(MAX_RTVS - 1);
            s
        });
        let create_rtv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const c_void,
            D3D12_CPU_DESCRIPTOR_HANDLE,
        ) = std::mem::transmute(vtable_slot(self.device, 20));
        let base = heap_cpu_start(self.rtv_heap);
        create_rtv(
            self.device,
            res,
            ptr::null(),
            D3D12_CPU_DESCRIPTOR_HANDLE {
                ptr: base.ptr + (slot as usize) * self.rtv_inc,
            },
        );
        slot
    }

    pub(super) unsafe fn alloc_dsv(&mut self, res: *mut c_void) -> u32 {
        let slot = self.free_dsvs.pop().unwrap_or_else(|| {
            let s = self.next_dsv;
            self.next_dsv = (self.next_dsv + 1).min(MAX_DSVS - 1);
            s
        });
        let create_dsv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const c_void,
            D3D12_CPU_DESCRIPTOR_HANDLE,
        ) = std::mem::transmute(vtable_slot(self.device, 21));
        let base = heap_cpu_start(self.dsv_heap);
        create_dsv(
            self.device,
            res,
            ptr::null(),
            D3D12_CPU_DESCRIPTOR_HANDLE {
                ptr: base.ptr + (slot as usize) * self.dsv_inc,
            },
        );
        slot
    }

    #[inline]
    pub(super) unsafe fn rtv_handle(&self, slot: u32) -> D3D12_CPU_DESCRIPTOR_HANDLE {
        D3D12_CPU_DESCRIPTOR_HANDLE {
            ptr: heap_cpu_start(self.rtv_heap).ptr + (slot as usize) * self.rtv_inc,
        }
    }

    #[inline]
    pub(super) unsafe fn dsv_handle(&self, slot: u32) -> D3D12_CPU_DESCRIPTOR_HANDLE {
        D3D12_CPU_DESCRIPTOR_HANDLE {
            ptr: heap_cpu_start(self.dsv_heap).ptr + (slot as usize) * self.dsv_inc,
        }
    }

    pub(super) unsafe fn stage_srv_triple(&mut self, s0: u32, s1: u32, s2: u32) -> D3D12_GPU_DESCRIPTOR_HANDLE {
        // Ensure we never overwrite shader-visible SRV descriptors still referenced by in-flight GPU command lists.
        while self.ring_in_flight_slots + self.current_cmd_srv_used + 3 > RING_USABLE_SRVS {
            if let Some((oldest_fv, count)) = self.ring_in_flight.pop_front() {
                self.wait_fence(oldest_fv);
                self.ring_in_flight_slots = self.ring_in_flight_slots.saturating_sub(count);
            } else {
                break;
            }
        }
        if self.ring_srv_cursor + 3 > RING_USABLE_SRVS {
            self.ring_srv_cursor = 0;
        }
        let dst_idx = self.ring_srv_cursor;
        self.ring_srv_cursor += 3;
        self.current_cmd_srv_used += 3;
        let cpu_src_base = heap_cpu_start(self.cpu_srv_heap);
        let cpu_dst_base = heap_cpu_start(self.gpu_srv_heap);
        let gpu_dst_base = heap_gpu_start(self.gpu_srv_heap);
        let copy_desc: unsafe extern "system" fn(
            *mut c_void,
            u32,
            D3D12_CPU_DESCRIPTOR_HANDLE,
            D3D12_CPU_DESCRIPTOR_HANDLE,
            u32,
        ) = std::mem::transmute(vtable_slot(self.device, 24));
        for (k, slot) in [s0, s1, s2].into_iter().enumerate() {
            copy_desc(
                self.device,
                1,
                D3D12_CPU_DESCRIPTOR_HANDLE {
                    ptr: cpu_dst_base.ptr + (dst_idx as usize + k) * self.srv_inc,
                },
                D3D12_CPU_DESCRIPTOR_HANDLE {
                    ptr: cpu_src_base.ptr + (slot as usize) * self.srv_inc,
                },
                D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,
            );
        }
        D3D12_GPU_DESCRIPTOR_HANDLE {
            ptr: gpu_dst_base.ptr + (dst_idx as u64) * (self.srv_inc as u64),
        }
    }

    #[inline]
    pub(super) unsafe fn sampler_gpu_handle(&self, tex: &D3dTextureEntry, nearest_mag: bool) -> D3D12_GPU_DESCRIPTOR_HANDLE {
        let idx: usize = if nearest_mag || tex.filtering == FILTER_NEAREST {
            0
        } else if !tex.mipmapped || tex.filtering < FILTER_TRILINEAR {
            1
        } else if tex.filtering >= FILTER_ANISO_16X {
            5
        } else if tex.filtering >= FILTER_ANISO_8X {
            4
        } else if tex.filtering >= FILTER_ANISO_4X {
            3
        } else {
            2
        };
        D3D12_GPU_DESCRIPTOR_HANDLE {
            ptr: heap_gpu_start(self.sampler_heap).ptr + (idx as u64) * (self.sampler_inc as u64),
        }
    }

    #[inline]

    pub(super) unsafe fn pso_for(&mut self, key: PsoKey) -> Option<*mut c_void> {
        if let Some(&pso) = self.psos.get(&key) {
            return Some(pso);
        }
        let (vs, ps) = match key.program {
            0 => (&self.vs_mesh, &self.ps_mesh),
            1 => (&self.vs_full, &self.ps_comp),
            _ => (&self.vs_full, &self.ps_down),
        };
        let mesh_inputs = [
            D3D12_INPUT_ELEMENT_DESC {
                SemanticName: c"POSITION".as_ptr(),
                SemanticIndex: 0,
                Format: DXGI_FORMAT_R32G32_FLOAT,
                InputSlot: 0,
                AlignedByteOffset: 0,
                InputSlotClass: 0,
                InstanceDataStepRate: 0,
            },
            D3D12_INPUT_ELEMENT_DESC {
                SemanticName: c"TEXCOORD".as_ptr(),
                SemanticIndex: 0,
                Format: DXGI_FORMAT_R32G32_FLOAT,
                InputSlot: 1,
                AlignedByteOffset: 0,
                InputSlotClass: 0,
                InstanceDataStepRate: 0,
            },
        ];
        let input_layout = match key.program {
            0 => D3D12_INPUT_LAYOUT_DESC {
                pInputElementDescs: mesh_inputs.as_ptr(),
                NumElements: 2,
            },
            _ => D3D12_INPUT_LAYOUT_DESC {
                pInputElementDescs: ptr::null(),
                NumElements: 0,
            },
        };

        // D3D12_BLEND: ZERO=1, ONE=2, SRC_ALPHA=5, INV_SRC_ALPHA=6, DEST_COLOR=9
        let rt_blend = match key.blend {
            0 => D3D12_RENDER_TARGET_BLEND_DESC {
                BlendEnable: 0,
                LogicOpEnable: 0,
                SrcBlend: 2,
                DestBlend: 1,
                BlendOp: 1,
                SrcBlendAlpha: 2,
                DestBlendAlpha: 1,
                BlendOpAlpha: 1,
                LogicOp: 0,
                RenderTargetWriteMask: if key.color_write { 0xf } else { 0 },
            },
            1 => D3D12_RENDER_TARGET_BLEND_DESC {
                BlendEnable: 1,
                LogicOpEnable: 0,
                SrcBlend: 2,      // ONE
                DestBlend: 6,     // INV_SRC_ALPHA
                BlendOp: 1,       // ADD
                SrcBlendAlpha: 2, // ONE
                DestBlendAlpha: 6,
                BlendOpAlpha: 1,
                LogicOp: 0,
                RenderTargetWriteMask: if key.color_write { 0xf } else { 0 },
            },
            2 => D3D12_RENDER_TARGET_BLEND_DESC {
                BlendEnable: 1,
                LogicOpEnable: 0,
                SrcBlend: 2,      // ONE
                DestBlend: 2,     // ONE
                BlendOp: 1,       // ADD
                SrcBlendAlpha: 1, // ZERO
                DestBlendAlpha: 2, // ONE
                BlendOpAlpha: 1,
                LogicOp: 0,
                RenderTargetWriteMask: if key.color_write { 0xf } else { 0 },
            },
            _ => D3D12_RENDER_TARGET_BLEND_DESC {
                BlendEnable: 1,
                LogicOpEnable: 0,
                SrcBlend: 9,      // DEST_COLOR
                DestBlend: 6,     // INV_SRC_ALPHA
                BlendOp: 1,       // ADD
                SrcBlendAlpha: 1, // ZERO
                DestBlendAlpha: 2, // ONE
                BlendOpAlpha: 1,
                LogicOp: 0,
                RenderTargetWriteMask: if key.color_write { 0xf } else { 0 },
            },
        };
        let empty_rt = D3D12_RENDER_TARGET_BLEND_DESC {
            BlendEnable: 0,
            LogicOpEnable: 0,
            SrcBlend: 2,
            DestBlend: 1,
            BlendOp: 1,
            SrcBlendAlpha: 2,
            DestBlendAlpha: 1,
            BlendOpAlpha: 1,
            LogicOp: 0,
            RenderTargetWriteMask: 0xf,
        };

        // D3D12_STENCIL_OP: KEEP=1, ZERO=2, REPLACE=3, INCR_SAT=4, INVERT=6
        // D3D12_COMPARISON_FUNC: EQUAL=3, NOT_EQUAL=6, ALWAYS=8
        let (st_enable, read_mask, write_mask, st_op) = if !key.has_dsv || key.stencil == 0 {
            (
                0,
                0xff,
                0xff,
                D3D12_DEPTH_STENCILOP_DESC {
                    StencilFailOp: 1,
                    StencilDepthFailOp: 1,
                    StencilPassOp: 1,
                    StencilFunc: 8,
                },
            )
        } else {
            match key.stencil {
                1 => (
                    1,
                    0xff,
                    0xff,
                    D3D12_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 3, // REPLACE
                        StencilFunc: 8,   // ALWAYS
                    },
                ),
                _ => (
                    1,
                    0xff,
                    0x00,
                    D3D12_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 1, // KEEP
                        StencilFunc: 3,   // EQUAL
                    },
                ),
            }
        };

        let mut rtv_formats = [0u32; 8];
        rtv_formats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;

        let desc = D3D12_GRAPHICS_PIPELINE_STATE_DESC {
            pRootSignature: self.root_sig,
            VS: D3D12_SHADER_BYTECODE {
                pShaderBytecode: vs.as_ptr() as *const c_void,
                BytecodeLength: vs.len(),
            },
            PS: D3D12_SHADER_BYTECODE {
                pShaderBytecode: ps.as_ptr() as *const c_void,
                BytecodeLength: ps.len(),
            },
            DS: D3D12_SHADER_BYTECODE {
                pShaderBytecode: ptr::null(),
                BytecodeLength: 0,
            },
            HS: D3D12_SHADER_BYTECODE {
                pShaderBytecode: ptr::null(),
                BytecodeLength: 0,
            },
            GS: D3D12_SHADER_BYTECODE {
                pShaderBytecode: ptr::null(),
                BytecodeLength: 0,
            },
            StreamOutput: D3D12_STREAM_OUTPUT_DESC {
                pSODeclaration: ptr::null(),
                NumEntries: 0,
                pBufferStrides: ptr::null(),
                NumStrides: 0,
                RasterizedStream: 0,
            },
            BlendState: D3D12_BLEND_DESC {
                AlphaToCoverageEnable: 0,
                IndependentBlendEnable: 0,
                RenderTarget: [
                    rt_blend, empty_rt, empty_rt, empty_rt, empty_rt, empty_rt, empty_rt, empty_rt,
                ],
            },
            SampleMask: 0xffffffff,
            RasterizerState: D3D12_RASTERIZER_DESC {
                FillMode: 3, // SOLID
                CullMode: match key.cull {
                    1 => 3, // BACK
                    2 => 2, // FRONT
                    _ => 1, // NONE
                },
                FrontCounterClockwise: 1,
                DepthBias: 0,
                DepthBiasClamp: 0.0,
                SlopeScaledDepthBias: 0.0,
                DepthClipEnable: 1,
                MultisampleEnable: if key.samples > 1 { 1 } else { 0 },
                AntialiasedLineEnable: 0,
                ForcedSampleCount: 0,
                ConservativeRaster: 0,
            },
            DepthStencilState: D3D12_DEPTH_STENCIL_DESC {
                DepthEnable: 0,
                DepthWriteMask: 0,
                DepthFunc: 8,
                StencilEnable: st_enable,
                StencilReadMask: read_mask,
                StencilWriteMask: write_mask,
                FrontFace: st_op,
                BackFace: st_op,
            },
            InputLayout: input_layout,
            IBStripCutValue: 0,
            PrimitiveTopologyType: D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE,
            NumRenderTargets: 1,
            RTVFormats: rtv_formats,
            DSVFormat: if key.has_dsv {
                DXGI_FORMAT_D24_UNORM_S8_UINT
            } else {
                DXGI_FORMAT_UNKNOWN
            },
            SampleDesc: DXGI_SAMPLE_DESC {
                Count: key.samples.max(1) as u32,
                Quality: 0,
            },
            NodeMask: 0,
            CachedPSO: D3D12_CACHED_PIPELINE_STATE {
                pCachedBlob: ptr::null(),
                CachedBlobSizeInBytes: 0,
            },
            Flags: 0,
        };

        let create_pso: unsafe extern "system" fn(
            *mut c_void,
            *const D3D12_GRAPHICS_PIPELINE_STATE_DESC,
            *const GUID,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 10));
        let mut pso: *mut c_void = ptr::null_mut();
        if create_pso(self.device, &desc, &IID_ID3D12_PIPELINE_STATE, &mut pso) == 0
            && !pso.is_null()
        {
            self.psos.insert(key, pso);
            Some(pso)
        } else {
            None
        }
    }

    pub(super) unsafe fn ensure_offscreen_d3d(
        &mut self,
        w: u32,
        h: u32,
        with_stencil: bool,
        slot: Option<D3dOffscreen>,
    ) -> Option<D3dOffscreen> {
        if let Some(existing) = slot {
            if existing.width >= w && existing.height >= h {
                return Some(existing);
            }
            let nw = w.max(existing.width).max(64);
            let nh = h.max(existing.height).max(64);
            let fv = self.pending_retire_fence();
            self.retire_rtv_at(existing.rtv_slot, fv);
            self.retire_cpu_srv_at(existing.srv_slot, fv);
            if let Some(ds_s) = existing.dsv_slot {
                self.retire_dsv_at(ds_s, fv);
            }
            self.retire_resource_at(existing.color_res, fv);
            self.retire_resource_at(existing.ds_res, fv);
            return self.make_new_offscreen(nw, nh, with_stencil);
        }
        self.make_new_offscreen(w.max(64), h.max(64), with_stencil)
    }

    pub(super) unsafe fn make_new_offscreen(
        &mut self,
        nw: u32,
        nh: u32,
        with_stencil: bool,
    ) -> Option<D3dOffscreen> {
        let col_clear = D3D12_CLEAR_VALUE {
            Format: DXGI_FORMAT_R8G8B8A8_UNORM,
            Value: D3D12_CLEAR_VALUE_UNION { Color: [0.0; 4] },
        };
        let color_res = self.create_committed_tex2d(
            nw,
            nh,
            1,
            1,
            DXGI_FORMAT_R8G8B8A8_UNORM,
            D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET,
            D3D12_RESOURCE_STATE_RENDER_TARGET,
            Some(col_clear),
        )?;
        let (ds_res, dsv_slot) = if with_stencil {
            let ds_clear = D3D12_CLEAR_VALUE {
                Format: DXGI_FORMAT_D24_UNORM_S8_UINT,
                Value: D3D12_CLEAR_VALUE_UNION {
                    DepthStencil: D3D12_DEPTH_STENCIL_VALUE {
                        Depth: 1.0,
                        Stencil: 0,
                    },
                },
            };
            let Some(ds) = self.create_committed_tex2d(
                nw,
                nh,
                1,
                1,
                DXGI_FORMAT_D24_UNORM_S8_UINT,
                D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL,
                D3D12_RESOURCE_STATE_DEPTH_WRITE,
                Some(ds_clear),
            ) else {
                com_release(color_res);
                return None;
            };
            let s = self.alloc_dsv(ds);
            (ds, Some(s))
        } else {
            (ptr::null_mut(), None)
        };
        let rtv_slot = self.alloc_rtv(color_res);
        let srv_slot = self.alloc_cpu_srv(color_res, DXGI_FORMAT_R8G8B8A8_UNORM, 1);
        Some(D3dOffscreen {
            color_res,
            color_state: D3D12_RESOURCE_STATE_RENDER_TARGET,
            rtv_slot,
            srv_slot,
            ds_res,
            dsv_slot,
            width: nw,
            height: nh,
        })
    }

    pub(super) unsafe fn ensure_snapshot_d3d(&mut self, w: u32, h: u32) -> Option<u32> {
        if !self.snapshot_res.is_null() && self.snapshot_w >= w && self.snapshot_h >= h {
            return self.snapshot_srv_slot;
        }
        let nw = w.max(self.snapshot_w).max(64);
        let nh = h.max(self.snapshot_h).max(64);
        let fv = self.pending_retire_fence();
        if let Some(s) = self.snapshot_srv_slot.take() {
            self.retire_cpu_srv_at(s, fv);
        }
        let old = self.snapshot_res;
        self.snapshot_res = ptr::null_mut();
        self.retire_resource_at(old, fv);
        let res = self.create_committed_tex2d(
            nw,
            nh,
            1,
            1,
            DXGI_FORMAT_R8G8B8A8_UNORM,
            D3D12_RESOURCE_FLAG_NONE,
            D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
            None,
        )?;
        let slot = self.alloc_cpu_srv(res, DXGI_FORMAT_R8G8B8A8_UNORM, 1);
        self.snapshot_res = res;
        self.snapshot_state = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
        self.snapshot_srv_slot = Some(slot);
        self.snapshot_w = nw;
        self.snapshot_h = nh;
        Some(slot)
    }

    pub(super) unsafe fn release_target_resources(&mut self, target: &mut D3d12Target) {
        let has_any = !target.resolve_res.is_null()
            || !target.msaa_res.is_null()
            || !target.ssaa_res.is_null()
            || !target.ds_res.is_null();
        if !has_any {
            target.external_state = D3D12_RESOURCE_STATE_COMMON;
            return;
        }
        let fv = if self.recording_cmd_list {
            self.next_fence_val
        } else if !self.is_device_removed() {
            self.signal_queue()
        } else {
            self.next_fence_val.saturating_sub(1)
        };
        if let Some(s) = target.resolve_rtv_slot.take() {
            self.retire_rtv_at(s, fv);
        }
        if let Some(s) = target.msaa_rtv_slot.take() {
            self.retire_rtv_at(s, fv);
        }
        if let Some(s) = target.ssaa_rtv_slot.take() {
            self.retire_rtv_at(s, fv);
        }
        if let Some(s) = target.ssaa_srv_slot.take() {
            self.retire_cpu_srv_at(s, fv);
        }
        if let Some(s) = target.dsv_slot.take() {
            self.retire_dsv_at(s, fv);
        }
        self.retire_resource_at(target.resolve_res, fv);
        self.retire_resource_at(target.msaa_res, fv);
        self.retire_resource_at(target.ssaa_res, fv);
        self.retire_resource_at(target.ds_res, fv);
        target.resolve_res = ptr::null_mut();
        target.msaa_res = ptr::null_mut();
        target.ssaa_res = ptr::null_mut();
        target.ds_res = ptr::null_mut();
        target.external_state = D3D12_RESOURCE_STATE_COMMON;
    }
}
