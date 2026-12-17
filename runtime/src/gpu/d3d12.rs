//! Native Windows Direct3D 12 `GpuBackend` (`P2L_GPU_BACKEND_D3D12`), sharing Skiko/Skia's
//! `ID3D12Device*` and `ID3D12CommandQueue*` on both `x86_64` and `aarch64` Windows with zero
//! external crate dependencies and automatic `D3D12_RESOURCE_STATE_COMMON` handoff.

#![allow(non_snake_case, non_camel_case_types, clippy::too_many_arguments)]

use super::{
    CullMode, FrameScratch, GpuBackend, HwBlend, LowOp, MaskSampling, MeshShaderMode, MipLevel,
    PassTarget, StencilMode, TargetInfo, TriSource, BACKEND_D3D12, FILTER_ANISO_16X,
    FILTER_ANISO_4X, FILTER_ANISO_8X, FILTER_NEAREST, FILTER_TRILINEAR,
};
use std::collections::{HashMap, VecDeque};
use std::ffi::{c_char, c_void, CStr, CString};
use std::ptr;

type HRESULT = i32;
type BOOL = i32;

#[repr(C)]
#[derive(Clone, Copy, PartialEq, Eq)]
struct GUID {
    data1: u32,
    data2: u16,
    data3: u16,
    data4: [u8; 8],
}

const IID_IUNKNOWN: GUID = GUID {
    data1: 0x0000_0000,
    data2: 0x0000,
    data3: 0x0000,
    data4: [0xc0, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x46],
};
const IID_IDXGIOBJECT: GUID = GUID {
    data1: 0xaec2_2fb8,
    data2: 0x76f3,
    data3: 0x4639,
    data4: [0x9b, 0xe0, 0x28, 0xeb, 0x43, 0xa6, 0x7a, 0x2e],
};
const IID_IDXGIDEVICESUBOBJECT: GUID = GUID {
    data1: 0x3d3e_0379,
    data2: 0xf9de,
    data3: 0x4d58,
    data4: [0xbb, 0x6c, 0x18, 0xd6, 0x29, 0x92, 0xf1, 0xa6],
};
const IID_IDXGISWAPCHAIN: GUID = GUID {
    data1: 0x310d_36a0,
    data2: 0xd2e7,
    data3: 0x4c0a,
    data4: [0xaa, 0x04, 0x6a, 0x9d, 0x23, 0xb8, 0x88, 0x6a],
};
const IID_IDXGISWAPCHAIN1: GUID = GUID {
    data1: 0x790a_45f7,
    data2: 0x0d42,
    data3: 0x4876,
    data4: [0x98, 0x3a, 0x0a, 0x55, 0xcf, 0xe6, 0xf4, 0xaa],
};
const IID_IDXGISWAPCHAIN2: GUID = GUID {
    data1: 0xa8be_2ac4,
    data2: 0x199f,
    data3: 0x4946,
    data4: [0xb3, 0x31, 0x79, 0x59, 0x9f, 0xb9, 0x8d, 0xe7],
};
const IID_IDXGISWAPCHAIN3: GUID = GUID {
    data1: 0x94d9_9bdb,
    data2: 0xf1f8,
    data3: 0x4ab0,
    data4: [0xb2, 0x36, 0x7d, 0xa0, 0x17, 0x0e, 0xda, 0xb1],
};
const IID_ID3D12_DEVICE: GUID = GUID {
    data1: 0x1898_19f1,
    data2: 0x1db6,
    data3: 0x4b57,
    data4: [0xbe, 0x54, 0x18, 0x21, 0x33, 0x9b, 0x85, 0xf7],
};
const IID_ID3D12_COMMAND_QUEUE: GUID = GUID {
    data1: 0x0ec8_70a6,
    data2: 0x5d7e,
    data3: 0x4c22,
    data4: [0x8c, 0xfc, 0x5b, 0xaa, 0xe0, 0x76, 0x16, 0xed],
};
const IID_ID3D12_COMMAND_ALLOCATOR: GUID = GUID {
    data1: 0x6102_dee4,
    data2: 0xaf59,
    data3: 0x4b09,
    data4: [0xb9, 0x99, 0xb4, 0x4d, 0x73, 0xf0, 0x9b, 0x24],
};
const IID_ID3D12_GRAPHICS_COMMAND_LIST: GUID = GUID {
    data1: 0x5b16_0d0f,
    data2: 0xac1b,
    data3: 0x4185,
    data4: [0x8b, 0xa8, 0xb3, 0xae, 0x42, 0xa5, 0xa4, 0x55],
};
const IID_ID3D12_DESCRIPTOR_HEAP: GUID = GUID {
    data1: 0x8efb_471d,
    data2: 0x616c,
    data3: 0x4f49,
    data4: [0x90, 0xf7, 0x12, 0x7b, 0xb7, 0x63, 0xfa, 0x51],
};
const IID_ID3D12_RESOURCE: GUID = GUID {
    data1: 0x6964_42be,
    data2: 0xa72e,
    data3: 0x4059,
    data4: [0xbc, 0x79, 0x5b, 0x5c, 0x98, 0x04, 0x0f, 0xad],
};
const IID_ID3D12_ROOT_SIGNATURE: GUID = GUID {
    data1: 0xc54a_6b66,
    data2: 0x72df,
    data3: 0x4ee8,
    data4: [0x8b, 0xe5, 0xa9, 0x46, 0xa1, 0x42, 0x92, 0x14],
};
const IID_ID3D12_PIPELINE_STATE: GUID = GUID {
    data1: 0x765a_30f3,
    data2: 0xf624,
    data3: 0x4c6f,
    data4: [0xa8, 0x28, 0xac, 0xe9, 0x48, 0x62, 0x24, 0x45],
};
const IID_ID3D12_FENCE: GUID = GUID {
    data1: 0x0a75_3dcf,
    data2: 0xc4d8,
    data3: 0x4b91,
    data4: [0xad, 0xf6, 0xbe, 0x5a, 0x60, 0xd9, 0x5a, 0x76],
};
const IID_IDXGIFACTORY4: GUID = GUID {
    data1: 0x1bc6_ea02,
    data2: 0xef36,
    data3: 0x464f,
    data4: [0xbf, 0x0c, 0x21, 0xca, 0x39, 0xe5, 0x16, 0x8a],
};
const IID_IDXGIFACTORY5: GUID = GUID {
    data1: 0x7632_e1f5,
    data2: 0xee65,
    data3: 0x4dca,
    data4: [0x87, 0xfd, 0x84, 0xcd, 0x75, 0xf8, 0x83, 0x8d],
};
const IID_IDXGIADAPTER1: GUID = GUID {
    data1: 0x2903_8f61,
    data2: 0x3839,
    data3: 0x4626,
    data4: [0x91, 0xfd, 0x08, 0x68, 0x79, 0x01, 0x1a, 0x05],
};

#[repr(C)]
struct MEMORY_BASIC_INFORMATION {
    BaseAddress: *mut c_void,
    AllocationBase: *mut c_void,
    AllocationProtect: u32,
    PartitionId: u16,
    RegionSize: usize,
    State: u32,
    Protect: u32,
    Type: u32,
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct LUID {
    LowPart: u32,
    HighPart: i32,
}

#[repr(C)]
struct DXGI_ADAPTER_DESC1 {
    Description: [u16; 128],
    VendorId: u32,
    DeviceId: u32,
    SubSysId: u32,
    Revision: u32,
    DedicatedVideoMemory: usize,
    DedicatedSystemMemory: usize,
    SharedSystemMemory: usize,
    AdapterLuid: LUID,
    Flags: u32,
}

#[link(name = "kernel32", kind = "dylib")]
extern "system" {
    fn VirtualQuery(
        lpAddress: *const c_void,
        lpBuffer: *mut MEMORY_BASIC_INFORMATION,
        dwLength: usize,
    ) -> usize;
    fn LoadLibraryA(lpLibFileName: *const c_char) -> *mut c_void;
    fn GetProcAddress(hModule: *mut c_void, lpProcName: *const c_char) -> *mut c_void;
    fn CreateEventA(
        lpEventAttributes: *mut c_void,
        bManualReset: BOOL,
        bInitialState: BOOL,
        lpName: *const c_char,
    ) -> *mut c_void;
    fn WaitForSingleObject(hHandle: *mut c_void, dwMilliseconds: u32) -> u32;
    fn CloseHandle(hObject: *mut c_void) -> BOOL;
}

#[link(name = "user32", kind = "dylib")]
extern "system" {
    fn IsWindow(hWnd: *mut c_void) -> BOOL;
}

#[link(name = "dxgi", kind = "dylib")]
extern "system" {
    fn CreateDXGIFactory1(riid: *const GUID, ppFactory: *mut *mut c_void) -> HRESULT;
}

#[link(name = "d3d12", kind = "dylib")]
extern "system" {
    fn D3D12SerializeRootSignature(
        pRootSignature: *const D3D12_ROOT_SIGNATURE_DESC,
        Version: u32,
        ppBlob: *mut *mut c_void,
        ppErrorBlob: *mut *mut c_void,
    ) -> HRESULT;
}

unsafe fn is_readable_range(addr: usize, len: usize) -> bool {
    if addr < 0x10000 || len == 0 {
        return false;
    }
    let Some(end) = addr.checked_add(len) else { return false };
    let mut cur = addr;
    while cur < end {
        let mut mbi: MEMORY_BASIC_INFORMATION = std::mem::zeroed();
        let queried = VirtualQuery(
            cur as *const c_void,
            &mut mbi,
            std::mem::size_of::<MEMORY_BASIC_INFORMATION>(),
        );
        if queried == 0 || mbi.State != 0x1000 {
            return false; // must be MEM_COMMIT
        }
        // Reject PAGE_NOACCESS (0x01) and PAGE_GUARD (0x100).
        if (mbi.Protect & 0x101) != 0 || (mbi.Protect & (0x02 | 0x04 | 0x08 | 0x20 | 0x40 | 0x80)) == 0 {
            return false;
        }
        let region_end = (mbi.BaseAddress as usize).saturating_add(mbi.RegionSize);
        if region_end <= cur {
            return false;
        }
        cur = region_end;
    }
    true
}

#[inline]
unsafe fn vtable_slot(com_ptr: *mut c_void, index: usize) -> *const c_void {
    let vtbl = *(com_ptr as *const *const *const c_void);
    *vtbl.add(index)
}

#[inline]
unsafe fn com_add_ref(com_ptr: *mut c_void) {
    if !com_ptr.is_null() {
        let f: unsafe extern "system" fn(*mut c_void) -> u32 =
            std::mem::transmute(vtable_slot(com_ptr, 1));
        f(com_ptr);
    }
}

#[inline]
unsafe fn com_release(com_ptr: *mut c_void) {
    if !com_ptr.is_null() {
        let f: unsafe extern "system" fn(*mut c_void) -> u32 =
            std::mem::transmute(vtable_slot(com_ptr, 2));
        f(com_ptr);
    }
}

unsafe fn verify_com_iid(com_ptr: usize, iid: &GUID) -> bool {
    if (com_ptr & 0x7) != 0 || !is_readable_range(com_ptr, 8) {
        return false;
    }
    let vtbl = *(com_ptr as *const usize);
    if (vtbl & 0x7) != 0 || !is_readable_range(vtbl, 24) {
        return false;
    }
    let qi_fn_addr = *(vtbl as *const usize);
    if !is_readable_range(qi_fn_addr, 4) {
        return false;
    }
    let qi: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(qi_fn_addr);
    let mut out: *mut c_void = ptr::null_mut();
    let hr = qi(com_ptr as *mut c_void, iid, &mut out);
    if hr == 0 && !out.is_null() {
        com_release(out);
        true
    } else {
        false
    }
}

/// Safely probes Skiko's C++ `DirectXDevice` struct (`Direct3DRedrawer.device`) with 4-layer
/// memory, HWND, duplicate-field, and `IUnknown::QueryInterface` validation.
pub fn probe_skiko_d3d12(
    directx_device_ptr: u64,
    expected_hwnd: u64,
    out_device: &mut u64,
    out_queue: &mut u64,
) -> bool {
    let addr = directx_device_ptr as usize;
    if addr == 0 || (addr & 0x7) != 0 {
        return false;
    }
    unsafe {
        // Skiko's DirectXDevice starts with:
        // +0: HWND hWnd
        // +8: GrD3DBackendContext.fAdapter
        // +16: GrD3DBackendContext.fDevice
        // +24: GrD3DBackendContext.fQueue
        // ...
        // +48: gr_cp<ID3D12Device> device (exact duplicate of +16)
        // +56: gr_cp<IDXGISwapChain3> swapChain
        // +64: gr_cp<ID3D12CommandQueue> queue (exact duplicate of +24)
        if !is_readable_range(addr, 72) {
            return false;
        }
        let words = std::slice::from_raw_parts(addr as *const u64, 9);
        let hwnd = words[0];
        if hwnd == 0 || (expected_hwnd != 0 && hwnd != expected_hwnd) {
            return false;
        }
        if IsWindow(hwnd as *mut c_void) == 0 {
            return false;
        }
        let dev = words[2];
        let queue = words[3];
        if dev == 0 || queue == 0 || dev != words[6] || queue != words[8] {
            return false;
        }
        if !verify_com_iid(dev as usize, &IID_ID3D12_DEVICE)
            || !verify_com_iid(queue as usize, &IID_ID3D12_COMMAND_QUEUE)
        {
            return false;
        }
        *out_device = dev;
        *out_queue = queue;
        true
    }
}

const DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING: u32 = 0x800;
const DXGI_PRESENT_ALLOW_TEARING: u32 = 0x200;
const DXGI_SCALING_NONE: u32 = 1;
const DXGI_MWA_NO_ALT_ENTER: u32 = 2;
const DXGI_FEATURE_PRESENT_ALLOW_TEARING: u32 = 0;

#[repr(C)]
#[derive(Clone, Copy)]
struct DXGI_SWAP_CHAIN_DESC1 {
    Width: u32,
    Height: u32,
    Format: u32,
    Stereo: BOOL,
    SampleDesc: DXGI_SAMPLE_DESC,
    BufferUsage: u32,
    BufferCount: u32,
    Scaling: u32,
    SwapEffect: u32,
    AlphaMode: u32,
    Flags: u32,
}

unsafe fn is_writable_range(addr: usize, len: usize) -> bool {
    if addr < 0x10000 || len == 0 {
        return false;
    }
    let Some(end) = addr.checked_add(len) else { return false };
    let mut cur = addr;
    while cur < end {
        let mut mbi: MEMORY_BASIC_INFORMATION = std::mem::zeroed();
        let queried = VirtualQuery(
            cur as *const c_void,
            &mut mbi,
            std::mem::size_of::<MEMORY_BASIC_INFORMATION>(),
        );
        if queried == 0 || mbi.State != 0x1000 {
            return false;
        }
        // PAGE_READWRITE (0x04), PAGE_WRITECOPY (0x08), PAGE_EXECUTE_READWRITE (0x40), PAGE_EXECUTE_WRITECOPY (0x80)
        if (mbi.Protect & 0x101) != 0 || (mbi.Protect & (0x04 | 0x08 | 0x40 | 0x80)) == 0 {
            return false;
        }
        let region_end = (mbi.BaseAddress as usize).saturating_add(mbi.RegionSize);
        if region_end <= cur {
            return false;
        }
        cur = region_end;
    }
    true
}

#[inline]
unsafe fn com_release_ret(com_ptr: *mut c_void) -> u32 {
    if !com_ptr.is_null() {
        let f: unsafe extern "system" fn(*mut c_void) -> u32 =
            std::mem::transmute(vtable_slot(com_ptr, 2));
        f(com_ptr)
    } else {
        0
    }
}

#[repr(transparent)]
struct TearingVtbl([*const c_void; 40]);
unsafe impl Sync for TearingVtbl {}

#[repr(C)]
struct TearingSwapChain3 {
    vtbl: *const TearingVtbl,
    ref_count: std::sync::atomic::AtomicU32,
    inner: *mut c_void,
}

impl TearingSwapChain3 {
    unsafe fn wrap(inner: *mut c_void) -> *mut c_void {
        let boxed = Box::new(Self {
            vtbl: &TEARING_SWAPCHAIN3_VTBL,
            ref_count: std::sync::atomic::AtomicU32::new(1),
            inner,
        });
        Box::into_raw(boxed) as *mut c_void
    }
}

unsafe extern "system" fn tsc_qi(this: *mut c_void, riid: *const GUID, ppv: *mut *mut c_void) -> HRESULT {
    if ppv.is_null() {
        return -2147467261i32; // E_POINTER
    }
    if riid.is_null() {
        *ppv = ptr::null_mut();
        return -2147467261i32;
    }
    let g = *riid;
    if g == IID_IUNKNOWN
        || g == IID_IDXGIOBJECT
        || g == IID_IDXGIDEVICESUBOBJECT
        || g == IID_IDXGISWAPCHAIN
        || g == IID_IDXGISWAPCHAIN1
        || g == IID_IDXGISWAPCHAIN2
        || g == IID_IDXGISWAPCHAIN3
    {
        tsc_add_ref(this);
        *ppv = this;
        return 0;
    }
    let me = &*(this as *const TearingSwapChain3);
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(me.inner, 0));
    f(me.inner, riid, ppv)
}

unsafe extern "system" fn tsc_add_ref(this: *mut c_void) -> u32 {
    let me = &*(this as *const TearingSwapChain3);
    me.ref_count.fetch_add(1, std::sync::atomic::Ordering::Relaxed) + 1
}

unsafe extern "system" fn tsc_release(this: *mut c_void) -> u32 {
    let me = &*(this as *const TearingSwapChain3);
    let prev = me.ref_count.fetch_sub(1, std::sync::atomic::Ordering::Release);
    if prev == 1 {
        std::sync::atomic::fence(std::sync::atomic::Ordering::Acquire);
        let inner = me.inner;
        drop(Box::from_raw(this as *mut TearingSwapChain3));
        com_release(inner);
        0
    } else {
        prev - 1
    }
}

unsafe extern "system" fn tsc_set_priv(this: *mut c_void, a: *const GUID, b: u32, c: *const c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, u32, *const c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 3));
    f(inner, a, b, c)
}
unsafe extern "system" fn tsc_set_priv_if(this: *mut c_void, a: *const GUID, b: *const c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, *const c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 4));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_get_priv(this: *mut c_void, a: *const GUID, b: *mut u32, c: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, *mut u32, *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 5));
    f(inner, a, b, c)
}
unsafe extern "system" fn tsc_get_parent(this: *mut c_void, a: *const GUID, b: *mut *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 6));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_get_device(this: *mut c_void, a: *const GUID, b: *mut *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 7));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_present(this: *mut c_void, sync_interval: u32, flags: u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, u32) -> HRESULT = std::mem::transmute(vtable_slot(inner, 8));
    if sync_interval == 0 && (flags & DXGI_PRESENT_ALLOW_TEARING) == 0 {
        let hr = f(inner, 0, flags | DXGI_PRESENT_ALLOW_TEARING);
        if hr >= 0 {
            return hr;
        }
    }
    f(inner, sync_interval, flags)
}
unsafe extern "system" fn tsc_get_buffer(this: *mut c_void, a: u32, b: *const GUID, c: *mut *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, *const GUID, *mut *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 9));
    f(inner, a, b, c)
}
unsafe extern "system" fn tsc_set_fs(this: *mut c_void, a: BOOL, b: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, BOOL, *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 10));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_get_fs(this: *mut c_void, a: *mut BOOL, b: *mut *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut BOOL, *mut *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 11));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_get_desc(this: *mut c_void, a: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 12));
    f(inner, a)
}
unsafe extern "system" fn tsc_resize_buffers(this: *mut c_void, count: u32, w: u32, h: u32, fmt: u32, flags: u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, u32, u32, u32, u32) -> HRESULT = std::mem::transmute(vtable_slot(inner, 13));
    let hr = f(inner, count, w, h, fmt, flags | DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING);
    if hr >= 0 {
        hr
    } else {
        f(inner, count, w, h, fmt, flags)
    }
}
unsafe extern "system" fn tsc_resize_target(this: *mut c_void, a: *const c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 14));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_output(this: *mut c_void, a: *mut *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 15));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_stats(this: *mut c_void, a: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 16));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_present_cnt(this: *mut c_void, a: *mut u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut u32) -> HRESULT = std::mem::transmute(vtable_slot(inner, 17));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_desc1(this: *mut c_void, a: *mut DXGI_SWAP_CHAIN_DESC1) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut DXGI_SWAP_CHAIN_DESC1) -> HRESULT = std::mem::transmute(vtable_slot(inner, 18));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_fs_desc(this: *mut c_void, a: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 19));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_hwnd(this: *mut c_void, a: *mut *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 20));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_core_win(this: *mut c_void, a: *const GUID, b: *mut *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 21));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_present1(this: *mut c_void, sync_interval: u32, flags: u32, params: *const c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, u32, *const c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 22));
    if sync_interval == 0 && (flags & DXGI_PRESENT_ALLOW_TEARING) == 0 {
        let hr = f(inner, 0, flags | DXGI_PRESENT_ALLOW_TEARING, params);
        if hr >= 0 {
            return hr;
        }
    }
    f(inner, sync_interval, flags, params)
}
unsafe extern "system" fn tsc_is_temp_mono(this: *mut c_void) -> BOOL {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void) -> BOOL = std::mem::transmute(vtable_slot(inner, 23));
    f(inner)
}
unsafe extern "system" fn tsc_get_restrict(this: *mut c_void, a: *mut *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 24));
    f(inner, a)
}
unsafe extern "system" fn tsc_set_bg(this: *mut c_void, a: *const c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 25));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_bg(this: *mut c_void, a: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 26));
    f(inner, a)
}
unsafe extern "system" fn tsc_set_rot(this: *mut c_void, a: u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32) -> HRESULT = std::mem::transmute(vtable_slot(inner, 27));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_rot(this: *mut c_void, a: *mut u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut u32) -> HRESULT = std::mem::transmute(vtable_slot(inner, 28));
    f(inner, a)
}
unsafe extern "system" fn tsc_set_src_size(this: *mut c_void, a: u32, b: u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, u32) -> HRESULT = std::mem::transmute(vtable_slot(inner, 29));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_get_src_size(this: *mut c_void, a: *mut u32, b: *mut u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut u32, *mut u32) -> HRESULT = std::mem::transmute(vtable_slot(inner, 30));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_set_max_lat(this: *mut c_void, a: u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32) -> HRESULT = std::mem::transmute(vtable_slot(inner, 31));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_max_lat(this: *mut c_void, a: *mut u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut u32) -> HRESULT = std::mem::transmute(vtable_slot(inner, 32));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_wait_obj(this: *mut c_void) -> *mut c_void {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void) -> *mut c_void = std::mem::transmute(vtable_slot(inner, 33));
    f(inner)
}
unsafe extern "system" fn tsc_set_mat(this: *mut c_void, a: *const c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 34));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_mat(this: *mut c_void, a: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut c_void) -> HRESULT = std::mem::transmute(vtable_slot(inner, 35));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_back_idx(this: *mut c_void) -> u32 {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void) -> u32 = std::mem::transmute(vtable_slot(inner, 36));
    f(inner)
}
unsafe extern "system" fn tsc_check_cs(this: *mut c_void, a: u32, b: *mut u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, *mut u32) -> HRESULT = std::mem::transmute(vtable_slot(inner, 37));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_set_cs1(this: *mut c_void, a: u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32) -> HRESULT = std::mem::transmute(vtable_slot(inner, 38));
    f(inner, a)
}
unsafe extern "system" fn tsc_resize_buffers1(
    this: *mut c_void,
    count: u32,
    w: u32,
    h: u32,
    fmt: u32,
    flags: u32,
    mask: *const u32,
    queues: *const *mut c_void,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, u32, u32, u32, u32, *const u32, *const *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 39));
    let hr = f(inner, count, w, h, fmt, flags | DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING, mask, queues);
    if hr >= 0 {
        hr
    } else {
        f(inner, count, w, h, fmt, flags, mask, queues)
    }
}

static TEARING_SWAPCHAIN3_VTBL: TearingVtbl = TearingVtbl([
    tsc_qi as *const c_void,
    tsc_add_ref as *const c_void,
    tsc_release as *const c_void,
    tsc_set_priv as *const c_void,
    tsc_set_priv_if as *const c_void,
    tsc_get_priv as *const c_void,
    tsc_get_parent as *const c_void,
    tsc_get_device as *const c_void,
    tsc_present as *const c_void,
    tsc_get_buffer as *const c_void,
    tsc_set_fs as *const c_void,
    tsc_get_fs as *const c_void,
    tsc_get_desc as *const c_void,
    tsc_resize_buffers as *const c_void,
    tsc_resize_target as *const c_void,
    tsc_get_output as *const c_void,
    tsc_get_stats as *const c_void,
    tsc_get_present_cnt as *const c_void,
    tsc_get_desc1 as *const c_void,
    tsc_get_fs_desc as *const c_void,
    tsc_get_hwnd as *const c_void,
    tsc_get_core_win as *const c_void,
    tsc_present1 as *const c_void,
    tsc_is_temp_mono as *const c_void,
    tsc_get_restrict as *const c_void,
    tsc_set_bg as *const c_void,
    tsc_get_bg as *const c_void,
    tsc_set_rot as *const c_void,
    tsc_get_rot as *const c_void,
    tsc_set_src_size as *const c_void,
    tsc_get_src_size as *const c_void,
    tsc_set_max_lat as *const c_void,
    tsc_get_max_lat as *const c_void,
    tsc_get_wait_obj as *const c_void,
    tsc_set_mat as *const c_void,
    tsc_get_mat as *const c_void,
    tsc_get_back_idx as *const c_void,
    tsc_check_cs as *const c_void,
    tsc_set_cs1 as *const c_void,
    tsc_resize_buffers1 as *const c_void,
]);

unsafe fn wait_d3d12_queue_idle(device: *mut c_void, queue: *mut c_void) -> bool {
    // ID3D12Device::CreateFence is vtable slot 36.
    let create_fence: unsafe extern "system" fn(*mut c_void, u64, u32, *const GUID, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(device, 36));
    let mut fence: *mut c_void = ptr::null_mut();
    if create_fence(device, 0, 0, &IID_ID3D12_FENCE, &mut fence) < 0 || fence.is_null() {
        return false;
    }
    // ID3D12CommandQueue::Signal is vtable slot 14.
    let q_signal: unsafe extern "system" fn(*mut c_void, *mut c_void, u64) -> HRESULT =
        std::mem::transmute(vtable_slot(queue, 14));
    if q_signal(queue, fence, 1) < 0 {
        com_release(fence);
        return false;
    }
    // ID3D12Fence::GetCompletedValue is slot 8; SetEventOnCompletion is slot 9.
    let get_completed: unsafe extern "system" fn(*mut c_void) -> u64 =
        std::mem::transmute(vtable_slot(fence, 8));
    if get_completed(fence) < 1 {
        let ev = CreateEventA(ptr::null_mut(), 0, 0, ptr::null());
        if !ev.is_null() {
            let set_ev: unsafe extern "system" fn(*mut c_void, u64, *mut c_void) -> HRESULT =
                std::mem::transmute(vtable_slot(fence, 9));
            if set_ev(fence, 1, ev) >= 0 {
                WaitForSingleObject(ev, 2000);
            }
            CloseHandle(ev);
        }
    }
    let ok = get_completed(fence) >= 1;
    com_release(fence);
    ok
}

/// Upgrades Skiko's HWND-backed `IDXGISwapChain3` on `DirectXDevice` in-place to support
/// `DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING` (`Present(0, DXGI_PRESENT_ALLOW_TEARING)` + `DXGI_SCALING_NONE`),
/// unlocking uncapped >240 FPS on Windows 10/11 DWM when VSync is off and preventing bilinear
/// backbuffer stretching during HiDPI window resizes. Must be called on the EDT after Skiko's
/// `Direct3DContextHandler.disposeCanvas()` has released Skia's backbuffer surface wrappers.
pub fn enable_skiko_d3d12_tearing(directx_device_ptr: u64, expected_hwnd: u64) -> bool {
    let mut dev_u64 = 0u64;
    let mut queue_u64 = 0u64;
    if !probe_skiko_d3d12(directx_device_ptr, expected_hwnd, &mut dev_u64, &mut queue_u64) {
        return false;
    }
    let addr = directx_device_ptr as usize;
    unsafe {
        if !is_writable_range(addr, 96) {
            return false;
        }
        let words = std::slice::from_raw_parts(addr as *const u64, 12);
        let hwnd = words[0] as *mut c_void;
        let sc_u64 = words[7];
        if sc_u64 == 0 || !verify_com_iid(sc_u64 as usize, &IID_IDXGISWAPCHAIN3) {
            return false;
        }
        let old_sc = sc_u64 as *mut c_void;
        // Already wrapped by TearingSwapChain3.
        if *(old_sc as *const usize) == (&TEARING_SWAPCHAIN3_VTBL as *const _ as usize) {
            return true;
        }

        let get_hwnd: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(old_sc, 20));
        let mut sc_hwnd: *mut c_void = ptr::null_mut();
        if get_hwnd(old_sc, &mut sc_hwnd) < 0 || sc_hwnd.is_null() || sc_hwnd != hwnd {
            return false;
        }

        let get_desc1: unsafe extern "system" fn(*mut c_void, *mut DXGI_SWAP_CHAIN_DESC1) -> HRESULT =
            std::mem::transmute(vtable_slot(old_sc, 18));
        let mut desc1: DXGI_SWAP_CHAIN_DESC1 = std::mem::zeroed();
        if get_desc1(old_sc, &mut desc1) < 0 || desc1.BufferCount != 2 {
            return false;
        }
        // Flip-model swapchains only (DXGI_SWAP_EFFECT_FLIP_SEQUENTIAL = 3, FLIP_DISCARD = 4).
        if desc1.SwapEffect != 3 && desc1.SwapEffect != 4 {
            return false;
        }

        // Query IDXGIFactory5 from the swapchain's own parent factory (fallback CreateDXGIFactory1).
        let get_parent: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(old_sc, 6));
        let mut factory5: *mut c_void = ptr::null_mut();
        if get_parent(old_sc, &IID_IDXGIFACTORY5, &mut factory5) < 0 || factory5.is_null() {
            let _ = CreateDXGIFactory1(&IID_IDXGIFACTORY5, &mut factory5);
        }
        if factory5.is_null() {
            return false;
        }

        let check_feat: unsafe extern "system" fn(*mut c_void, u32, *mut c_void, u32) -> HRESULT =
            std::mem::transmute(vtable_slot(factory5, 28));
        let mut allow_tearing: BOOL = 0;
        let feat_hr = check_feat(
            factory5,
            DXGI_FEATURE_PRESENT_ALLOW_TEARING,
            &mut allow_tearing as *mut BOOL as *mut c_void,
            std::mem::size_of::<BOOL>() as u32,
        );
        if feat_hr < 0 || allow_tearing == 0 {
            com_release(factory5);
            return false;
        }

        // Locate `buffers[0..1]` dynamically by matching GetBuffer(0) and GetBuffer(1) pointers.
        let get_buf: unsafe extern "system" fn(*mut c_void, u32, *const GUID, *mut *mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(old_sc, 9));
        let mut q_b0: *mut c_void = ptr::null_mut();
        let mut q_b1: *mut c_void = ptr::null_mut();
        if get_buf(old_sc, 0, &IID_ID3D12_RESOURCE, &mut q_b0) < 0 || q_b0.is_null() {
            com_release(factory5);
            return false;
        }
        if get_buf(old_sc, 1, &IID_ID3D12_RESOURCE, &mut q_b1) < 0 || q_b1.is_null() {
            com_release(q_b0);
            com_release(factory5);
            return false;
        }
        let b0_addr = q_b0 as u64;
        let b1_addr = q_b1 as u64;
        com_release(q_b0);
        com_release(q_b1);

        let mut buf_word_idx: Option<usize> = None;
        for idx in 9..16usize {
            if !is_readable_range(addr + idx * 8, 16) || !is_writable_range(addr + idx * 8, 16) {
                break;
            }
            let p0 = *((addr as *const u64).add(idx));
            let p1 = *((addr as *const u64).add(idx + 1));
            if p0 == b0_addr && p1 == b1_addr {
                buf_word_idx = Some(idx);
                break;
            }
        }
        let Some(b_idx) = buf_word_idx else {
            com_release(factory5);
            return false;
        };

        let device = dev_u64 as *mut c_void;
        let queue = queue_u64 as *mut c_void;
        if !wait_d3d12_queue_idle(device, queue) {
            com_release(factory5);
            return false;
        }

        let slots = addr as *mut u64;
        ptr::write(slots.add(b_idx), 0);
        ptr::write(slots.add(b_idx + 1), 0);
        ptr::write(slots.add(7), 0);
        com_release(b0_addr as *mut c_void);
        com_release(b1_addr as *mut c_void);
        let rem = com_release_ret(old_sc);
        if rem != 0 {
            // Another holder (e.g. external hook) still owns a reference to old_sc; restore untouched.
            com_add_ref(old_sc);
            let mut rb0: *mut c_void = ptr::null_mut();
            let mut rb1: *mut c_void = ptr::null_mut();
            let _ = get_buf(old_sc, 0, &IID_ID3D12_RESOURCE, &mut rb0);
            let _ = get_buf(old_sc, 1, &IID_ID3D12_RESOURCE, &mut rb1);
            ptr::write(slots.add(b_idx), rb0 as u64);
            ptr::write(slots.add(b_idx + 1), rb1 as u64);
            ptr::write(slots.add(7), old_sc as u64);
            com_release(factory5);
            return false;
        }

        // IDXGIFactory2::CreateSwapChainForHwnd is vtable slot 15.
        let create_sc_hwnd: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *mut c_void,
            *const DXGI_SWAP_CHAIN_DESC1,
            *const c_void,
            *mut c_void,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(factory5, 15));

        let mut new_sc1: *mut c_void = ptr::null_mut();
        let mut tearing_enabled = false;

        let mut try_desc = desc1;
        try_desc.Flags = desc1.Flags | DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING;
        try_desc.Scaling = DXGI_SCALING_NONE;
        if create_sc_hwnd(factory5, queue, sc_hwnd, &try_desc, ptr::null(), ptr::null_mut(), &mut new_sc1) >= 0
            && !new_sc1.is_null()
        {
            tearing_enabled = true;
        } else {
            new_sc1 = ptr::null_mut();
            try_desc.Scaling = desc1.Scaling;
            if create_sc_hwnd(factory5, queue, sc_hwnd, &try_desc, ptr::null(), ptr::null_mut(), &mut new_sc1) >= 0
                && !new_sc1.is_null()
            {
                tearing_enabled = true;
            } else {
                new_sc1 = ptr::null_mut();
                let _ = create_sc_hwnd(factory5, queue, sc_hwnd, &desc1, ptr::null(), ptr::null_mut(), &mut new_sc1);
            }
        }

        if new_sc1.is_null() {
            com_release(factory5);
            return false;
        }

        if tearing_enabled {
            // IDXGIFactory::MakeWindowAssociation is vtable slot 8.
            let assoc: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) -> HRESULT =
                std::mem::transmute(vtable_slot(factory5, 8));
            let _ = assoc(factory5, sc_hwnd, DXGI_MWA_NO_ALT_ENTER);
        }
        com_release(factory5);

        let qi: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(new_sc1, 0));
        let mut real_sc3: *mut c_void = ptr::null_mut();
        let q_hr = qi(new_sc1, &IID_IDXGISWAPCHAIN3, &mut real_sc3);
        com_release(new_sc1);
        if q_hr < 0 || real_sc3.is_null() {
            return false;
        }

        let new_get_buf: unsafe extern "system" fn(*mut c_void, u32, *const GUID, *mut *mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(real_sc3, 9));
        let mut nb0: *mut c_void = ptr::null_mut();
        let mut nb1: *mut c_void = ptr::null_mut();
        let _ = new_get_buf(real_sc3, 0, &IID_ID3D12_RESOURCE, &mut nb0);
        let _ = new_get_buf(real_sc3, 1, &IID_ID3D12_RESOURCE, &mut nb1);
        ptr::write(slots.add(b_idx), nb0 as u64);
        ptr::write(slots.add(b_idx + 1), nb1 as u64);

        let installed_sc = if tearing_enabled {
            TearingSwapChain3::wrap(real_sc3)
        } else {
            real_sc3
        };
        ptr::write(slots.add(7), installed_sc as u64);
        tearing_enabled
    }
}

// D3D12 constants & structs
const DXGI_FORMAT_UNKNOWN: u32 = 0;
const DXGI_FORMAT_R32G32B32A32_FLOAT: u32 = 2;
const DXGI_FORMAT_R32G32_FLOAT: u32 = 16;
const DXGI_FORMAT_R8G8B8A8_UNORM: u32 = 28;
const DXGI_FORMAT_R32_UINT: u32 = 42;
const DXGI_FORMAT_D24_UNORM_S8_UINT: u32 = 45;
const DXGI_FORMAT_B8G8R8A8_UNORM: u32 = 87;

const D3D12_COMMAND_LIST_TYPE_DIRECT: u32 = 0;

const D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV: u32 = 0;
const D3D12_DESCRIPTOR_HEAP_TYPE_SAMPLER: u32 = 1;
const D3D12_DESCRIPTOR_HEAP_TYPE_RTV: u32 = 2;
const D3D12_DESCRIPTOR_HEAP_TYPE_DSV: u32 = 3;

const D3D12_DESCRIPTOR_HEAP_FLAG_NONE: u32 = 0;
const D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE: u32 = 1;

const D3D12_HEAP_TYPE_DEFAULT: u32 = 1;
const D3D12_HEAP_TYPE_UPLOAD: u32 = 2;
const D3D12_HEAP_TYPE_READBACK: u32 = 3;

const D3D12_RESOURCE_DIMENSION_BUFFER: u32 = 1;
const D3D12_RESOURCE_DIMENSION_TEXTURE2D: u32 = 3;

const D3D12_TEXTURE_LAYOUT_UNKNOWN: u32 = 0;
const D3D12_TEXTURE_LAYOUT_ROW_MAJOR: u32 = 1;

const D3D12_RESOURCE_FLAG_NONE: u32 = 0;
const D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET: u32 = 0x1;
const D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL: u32 = 0x2;
const D3D12_RESOURCE_FLAG_ALLOW_SIMULTANEOUS_ACCESS: u32 = 0x20;

const D3D12_RESOURCE_STATE_COMMON: u32 = 0;
const D3D12_RESOURCE_STATE_GENERIC_READ: u32 = 0x1 | 0x2 | 0x40 | 0x80 | 0x200 | 0x800;
const D3D12_RESOURCE_STATE_RENDER_TARGET: u32 = 0x4;
const D3D12_RESOURCE_STATE_DEPTH_WRITE: u32 = 0x10;
const D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE: u32 = 0x80;
const D3D12_RESOURCE_STATE_COPY_DEST: u32 = 0x400;
const D3D12_RESOURCE_STATE_COPY_SOURCE: u32 = 0x800;
const D3D12_RESOURCE_STATE_RESOLVE_DEST: u32 = 0x1000;
const D3D12_RESOURCE_STATE_RESOLVE_SOURCE: u32 = 0x2000;

const D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST: u32 = 4;
const D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP: u32 = 5;

const D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE: u32 = 3;

const D3D12_CLEAR_FLAG_STENCIL: u32 = 0x2;

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct D3D12_CPU_DESCRIPTOR_HANDLE {
    ptr: usize,
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct D3D12_GPU_DESCRIPTOR_HANDLE {
    ptr: u64,
}

#[repr(C)]
struct D3D12_DESCRIPTOR_HEAP_DESC {
    Type: u32,
    NumDescriptors: u32,
    Flags: u32,
    NodeMask: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_HEAP_PROPERTIES {
    Type: u32,
    CPUPageProperty: u32,
    MemoryPoolPreference: u32,
    CreationNodeMask: u32,
    VisibleNodeMask: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct DXGI_SAMPLE_DESC {
    Count: u32,
    Quality: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_RESOURCE_DESC {
    Dimension: u32,
    Alignment: u64,
    Width: u64,
    Height: u32,
    DepthOrArraySize: u16,
    MipLevels: u16,
    Format: u32,
    SampleDesc: DXGI_SAMPLE_DESC,
    Layout: u32,
    Flags: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
union D3D12_CLEAR_VALUE_UNION {
    Color: [f32; 4],
    DepthStencil: D3D12_DEPTH_STENCIL_VALUE,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_DEPTH_STENCIL_VALUE {
    Depth: f32,
    Stencil: u8,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_CLEAR_VALUE {
    Format: u32,
    Value: D3D12_CLEAR_VALUE_UNION,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_RESOURCE_TRANSITION_BARRIER {
    pResource: *mut c_void,
    Subresource: u32,
    StateBefore: u32,
    StateAfter: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_RESOURCE_BARRIER {
    Type: u32, // 0 = Transition
    Flags: u32,
    Transition: D3D12_RESOURCE_TRANSITION_BARRIER,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_VIEWPORT {
    TopLeftX: f32,
    TopLeftY: f32,
    Width: f32,
    Height: f32,
    MinDepth: f32,
    MaxDepth: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_RECT {
    left: i32,
    top: i32,
    right: i32,
    bottom: i32,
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
    Type: u32, // 0 = SubresourceIndex, 1 = PlacedFootprint
    u: D3D12_TEXTURE_COPY_LOCATION_UNION,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_VERTEX_BUFFER_VIEW {
    BufferLocation: u64,
    SizeInBytes: u32,
    StrideInBytes: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_INDEX_BUFFER_VIEW {
    BufferLocation: u64,
    SizeInBytes: u32,
    Format: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_DESCRIPTOR_RANGE {
    RangeType: u32, // 0 = SRV, 3 = Sampler
    NumDescriptors: u32,
    BaseShaderRegister: u32,
    RegisterSpace: u32,
    OffsetInDescriptorsFromTableStart: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_ROOT_DESCRIPTOR_TABLE {
    NumDescriptorRanges: u32,
    pDescriptorRanges: *const D3D12_DESCRIPTOR_RANGE,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_ROOT_DESCRIPTOR {
    ShaderRegister: u32,
    RegisterSpace: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
union D3D12_ROOT_PARAMETER_UNION {
    DescriptorTable: D3D12_ROOT_DESCRIPTOR_TABLE,
    Descriptor: D3D12_ROOT_DESCRIPTOR,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_ROOT_PARAMETER {
    ParameterType: u32, // 0 = DescriptorTable, 2 = CBV
    u: D3D12_ROOT_PARAMETER_UNION,
    ShaderVisibility: u32, // 0 = All, 5 = Pixel
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_STATIC_SAMPLER_DESC {
    Filter: u32,
    AddressU: u32,
    AddressV: u32,
    AddressW: u32,
    MipLODBias: f32,
    MaxAnisotropy: u32,
    ComparisonFunc: u32,
    BorderColor: u32,
    MinLOD: f32,
    MaxLOD: f32,
    ShaderRegister: u32,
    RegisterSpace: u32,
    ShaderVisibility: u32,
}

#[repr(C)]
struct D3D12_ROOT_SIGNATURE_DESC {
    NumParameters: u32,
    pParameters: *const D3D12_ROOT_PARAMETER,
    NumStaticSamplers: u32,
    pStaticSamplers: *const D3D12_STATIC_SAMPLER_DESC,
    Flags: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_SAMPLER_DESC {
    Filter: u32,
    AddressU: u32,
    AddressV: u32,
    AddressW: u32,
    MipLODBias: f32,
    MaxAnisotropy: u32,
    ComparisonFunc: u32,
    BorderColor: [f32; 4],
    MinLOD: f32,
    MaxLOD: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_TEX2D_SRV {
    MostDetailedMip: u32,
    MipLevels: u32,
    PlaneSlice: u32,
    ResourceMinLODClamp: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
union D3D12_SHADER_RESOURCE_VIEW_DESC_UNION {
    Tex2D: D3D12_TEX2D_SRV,
    // Matches C++ union alignment (8 bytes from D3D12_BUFFER_SRV::FirstElement) and size (24 bytes).
    _pad_align8_size24: [u64; 3],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_SHADER_RESOURCE_VIEW_DESC {
    Format: u32,
    ViewDimension: u32, // 4 = TEXTURE2D
    Shader4ComponentMapping: u32, // 5768 = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING
    u: D3D12_SHADER_RESOURCE_VIEW_DESC_UNION,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_SHADER_BYTECODE {
    pShaderBytecode: *const c_void,
    BytecodeLength: usize,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_RENDER_TARGET_BLEND_DESC {
    BlendEnable: BOOL,
    LogicOpEnable: BOOL,
    SrcBlend: u32,
    DestBlend: u32,
    BlendOp: u32,
    SrcBlendAlpha: u32,
    DestBlendAlpha: u32,
    BlendOpAlpha: u32,
    LogicOp: u32,
    RenderTargetWriteMask: u8,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_BLEND_DESC {
    AlphaToCoverageEnable: BOOL,
    IndependentBlendEnable: BOOL,
    RenderTarget: [D3D12_RENDER_TARGET_BLEND_DESC; 8],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_RASTERIZER_DESC {
    FillMode: u32,
    CullMode: u32,
    FrontCounterClockwise: BOOL,
    DepthBias: i32,
    DepthBiasClamp: f32,
    SlopeScaledDepthBias: f32,
    DepthClipEnable: BOOL,
    MultisampleEnable: BOOL,
    AntialiasedLineEnable: BOOL,
    ForcedSampleCount: u32,
    ConservativeRaster: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_DEPTH_STENCILOP_DESC {
    StencilFailOp: u32,
    StencilDepthFailOp: u32,
    StencilPassOp: u32,
    StencilFunc: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_DEPTH_STENCIL_DESC {
    DepthEnable: BOOL,
    DepthWriteMask: u32,
    DepthFunc: u32,
    StencilEnable: BOOL,
    StencilReadMask: u8,
    StencilWriteMask: u8,
    FrontFace: D3D12_DEPTH_STENCILOP_DESC,
    BackFace: D3D12_DEPTH_STENCILOP_DESC,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_INPUT_ELEMENT_DESC {
    SemanticName: *const c_char,
    SemanticIndex: u32,
    Format: u32,
    InputSlot: u32,
    AlignedByteOffset: u32,
    InputSlotClass: u32,
    InstanceDataStepRate: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_INPUT_LAYOUT_DESC {
    pInputElementDescs: *const D3D12_INPUT_ELEMENT_DESC,
    NumElements: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_STREAM_OUTPUT_DESC {
    pSODeclaration: *const c_void,
    NumEntries: u32,
    pBufferStrides: *const u32,
    NumStrides: u32,
    RasterizedStream: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_CACHED_PIPELINE_STATE {
    pCachedBlob: *const c_void,
    CachedBlobSizeInBytes: usize,
}

#[repr(C)]
struct D3D12_GRAPHICS_PIPELINE_STATE_DESC {
    pRootSignature: *mut c_void,
    VS: D3D12_SHADER_BYTECODE,
    PS: D3D12_SHADER_BYTECODE,
    DS: D3D12_SHADER_BYTECODE,
    HS: D3D12_SHADER_BYTECODE,
    GS: D3D12_SHADER_BYTECODE,
    StreamOutput: D3D12_STREAM_OUTPUT_DESC,
    BlendState: D3D12_BLEND_DESC,
    SampleMask: u32,
    RasterizerState: D3D12_RASTERIZER_DESC,
    DepthStencilState: D3D12_DEPTH_STENCIL_DESC,
    InputLayout: D3D12_INPUT_LAYOUT_DESC,
    IBStripCutValue: u32,
    PrimitiveTopologyType: u32,
    NumRenderTargets: u32,
    RTVFormats: [u32; 8],
    DSVFormat: u32,
    SampleDesc: DXGI_SAMPLE_DESC,
    NodeMask: u32,
    CachedPSO: D3D12_CACHED_PIPELINE_STATE,
    Flags: u32,
}

#[repr(C)]
struct D3D12_FEATURE_DATA_MULTISAMPLE_QUALITY_LEVELS {
    Format: u32,
    SampleCount: u32,
    Flags: u32,
    NumQualityLevels: u32,
}

// Compile-time ABI layout verification against Windows SDK `d3d12.h` (64-bit x86_64 / aarch64).
const _: () = {
    assert!(std::mem::size_of::<D3D12_RESOURCE_DESC>() == 56);
    assert!(std::mem::size_of::<D3D12_CLEAR_VALUE>() == 20);
    assert!(std::mem::size_of::<D3D12_RESOURCE_BARRIER>() == 32);
    assert!(std::mem::size_of::<D3D12_TEXTURE_COPY_LOCATION>() == 48);
    assert!(std::mem::size_of::<D3D12_ROOT_PARAMETER>() == 32);
    assert!(std::mem::size_of::<D3D12_SAMPLER_DESC>() == 52);
    assert!(std::mem::size_of::<D3D12_SHADER_RESOURCE_VIEW_DESC>() == 40);
    assert!(std::mem::offset_of!(D3D12_SHADER_RESOURCE_VIEW_DESC, u) == 16);
    assert!(std::mem::size_of::<D3D12_GRAPHICS_PIPELINE_STATE_DESC>() == 656);
};

#[repr(C)]
#[derive(Clone, Copy)]
struct MeshUniforms {
    transform: [f32; 4],
    target_size: [f32; 2],
    _pad0: [f32; 2],
    solid_rgba: [f32; 4],
    mult_opacity: [f32; 4],
    screen_flags: [f32; 4],
    shader_kind: i32,
    flip_y: i32,
    _pad1: i32,
    _pad2: i32,
    homog_row0: [f32; 4],
    homog_row1: [f32; 4],
    homog_row2: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct CompositeUniforms {
    color_mode: i32,
    alpha_mode: i32,
    use_mask: i32,
    invert_mask: i32,
    mult_opacity: [f32; 4],
    screen_pad: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct LineUniforms {
    transform: [f32; 4],
    target_size: [f32; 2],
    width_px: f32,
    once_flag: f32,
    color_premul: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct PointUniforms {
    transform: [f32; 4],
    target_size: [f32; 2],
    radius_px: f32,
    ring_px: f32,
    fill_premul: [f32; 4],
    stroke_premul: [f32; 4],
    once_flag: f32,
    _pad: [f32; 3],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct DownsampleUniforms {
    inv_src_size: [f32; 2],
    _pad: [f32; 2],
}

const HLSL_SOURCE: &str = r#"
cbuffer Uniforms : register(b0) {
    float4 u_v0;
    float4 u_v1;
    float4 u_v2;
    float4 u_v3;
    float4 u_v4;
    int4   u_i5;
    float4 u_v6;
    float4 u_v7;
    float4 u_v8;
};

Texture2D<float4> tex0 : register(t0);
Texture2D<float4> tex1 : register(t1);
Texture2D<float4> tex2 : register(t2);
SamplerState samp0 : register(s0);
SamplerState sampLinear : register(s1);

struct MeshVSIn {
    float2 pos : POSITION;
    float2 uv  : TEXCOORD0;
};

struct MeshVSOut {
    float4 pos     : SV_Position;
    float2 uv      : TEXCOORD0;
    float2 raw_pos : TEXCOORD1;
};

MeshVSOut p2l_mesh_vs(MeshVSIn input) {
    float4 tr = u_v0;
    float2 ts = u_v1.xy;
    float2 px = float2(tr.x * input.pos.x + tr.y, tr.z * input.pos.y + tr.w);
    MeshVSOut o;
    o.pos = float4(px.x / ts.x * 2.0 - 1.0, 1.0 - px.y / ts.y * 2.0, 0.0, 1.0);
    o.uv = input.uv;
    o.raw_pos = input.pos;
    return o;
}

float4 p2l_mesh_fs(MeshVSOut input) : SV_Target0 {
    int shader_kind = u_i5.x;
    int flip_y = u_i5.y;
    if (shader_kind == 1) {
        return u_v2;
    }
    if (shader_kind == 2) {
        float a = tex0.Sample(samp0, input.uv).a;
        if (a <= 0.0) discard;
        return float4(0.0, 0.0, 0.0, a);
    }
    if (shader_kind == 3) {
        float art_a = tex0.Sample(samp0, input.uv).a;
        if (art_a <= 0.001) discard;
        float3 rp = float3(input.raw_pos, 1.0);
        float3 p = float3(dot(u_v6.xyz, rp), dot(u_v7.xyz, rp), dot(u_v8.xyz, rp));
        float2 suv = p.xy / max(abs(p.z), 1e-6) * sign(p.z);
        if (flip_y != 0) suv.y = 1.0 - suv.y;
        float4 ext = tex2.Sample(sampLinear, clamp(suv, 0.0, 1.0));
        if (ext.a <= 0.0) discard;
        float3 rgb = ext.rgb * u_v3.xyz;
        rgb += u_v4.xyz * (ext.a - rgb);
        float scale = art_a * u_v3.w;
        int mm = int(u_v4.w + 0.5);
        if (mm >= 1) {
            float m = tex1.Load(int3(int2(input.pos.xy), 0)).a;
            scale *= (mm == 2) ? (1.0 - m) : m;
        }
        if (scale <= 0.0) discard;
        return float4(rgb * scale, ext.a * scale);
    }
    float4 c = tex0.Sample(samp0, input.uv);
    if (c.a <= 0.0) discard;
    float3 rgb = c.rgb * u_v3.xyz;
    rgb += u_v4.xyz * (c.a - rgb);
    float scale = u_v3.w;
    int mm = int(u_v4.w + 0.5);
    if (mm >= 1) {
        float m = tex1.Load(int3(int2(input.pos.xy), 0)).a;
        scale *= (mm == 2) ? (1.0 - m) : m;
    }
    if (scale <= 0.0) discard;
    return float4(rgb * scale, c.a * scale);
}

struct FullOut {
    float4 pos : SV_Position;
};

FullOut p2l_fullscreen_vs(uint vid : SV_VertexID) {
    float2 corner = float2(float((vid << 1) & 2), float(vid & 2));
    FullOut o;
    o.pos = float4(corner.x * 2.0 - 1.0, 1.0 - corner.y * 2.0, 0.0, 1.0);
    return o;
}

float lum3(float3 c) { return 0.3 * c.r + 0.59 * c.g + 0.11 * c.b; }
float3 clipColor3(float3 c) {
    float l = lum3(c);
    float n = min(c.r, min(c.g, c.b));
    float x = max(c.r, max(c.g, c.b));
    if (n < 0.0) c = l + (c - l) * l / (l - n);
    if (x > 1.0) c = l + (c - l) * (1.0 - l) / (x - l);
    return c;
}
float3 setLum3(float3 c, float l) { return clipColor3(c + (l - lum3(c))); }
float sat3(float3 c) { return max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b)); }
float3 setSat3(float3 c, float s) {
    float mn = min(c.r, min(c.g, c.b));
    float mx = max(c.r, max(c.g, c.b));
    return (mx > mn) ? (c - mn) * s / (mx - mn) : float3(0.0, 0.0, 0.0);
}
float hardLightChannel(float base, float selector) {
    float doubled = 2.0 * selector - 1.0;
    return (selector <= 0.5) ? 2.0 * selector * base : base + doubled - base * doubled;
}
float softLightD(float x) {
    return (x <= 0.25) ? ((16.0 * x - 12.0) * x + 4.0) * x : sqrt(x);
}
float blendChannel(int colorMode, float b, float s) {
    if (colorMode == 1 || colorMode == 3 || colorMode == 4) return min(1.0, b + s);
    if (colorMode == 2 || colorMode == 6) return b * s;
    if (colorMode == 5) return min(b, s);
    if (colorMode == 7) return (b >= 1.0) ? 1.0 : ((s <= 0.0) ? 0.0 : 1.0 - min(1.0, (1.0 - b) / s));
    if (colorMode == 8) return max(0.0, b + s - 1.0);
    if (colorMode == 9) return max(b, s);
    if (colorMode == 10) return b + s - b * s;
    if (colorMode == 11) return (b <= 0.0) ? 0.0 : ((s >= 1.0) ? 1.0 : min(1.0, b / (1.0 - s)));
    if (colorMode == 12) return hardLightChannel(s, b);
    if (colorMode == 13) return (s <= 0.5) ? b - (1.0 - 2.0 * s) * b * (1.0 - b) : b + (2.0 * s - 1.0) * (softLightD(b) - b);
    if (colorMode == 14) return hardLightChannel(b, s);
    if (colorMode == 15) return clamp(b + 2.0 * s - 1.0, 0.0, 1.0);
    return s;
}
float3 blendColor3(int colorMode, float3 Cb, float3 Cs) {
    if (colorMode == 16) return setLum3(setSat3(Cs, sat3(Cb)), lum3(Cb));
    if (colorMode == 17) return setLum3(Cs, lum3(Cb));
    return float3(blendChannel(colorMode, Cb.r, Cs.r), blendChannel(colorMode, Cb.g, Cs.g), blendChannel(colorMode, Cb.b, Cs.b));
}

float4 p2l_composite_fs(FullOut input) : SV_Target0 {
    int4 modes = asint(u_v0);
    int color_mode = modes.x;
    int alpha_mode = modes.y;
    int use_mask = modes.z;
    int invert_mask = modes.w;
    float3 mult_col = u_v1.xyz;
    float opacity = u_v1.w;
    float3 scr_col = u_v2.xyz;

    int3 px = int3(int2(input.pos.xy), 0);
    float4 layer = tex0.Load(px);
    float layerScale = opacity;
    if (use_mask != 0) {
        float cov = tex2.Load(px).a;
        layerScale *= (invert_mask != 0) ? (1.0 - cov) : cov;
    }
    layer *= layerScale;
    if (layer.a <= 0.0) discard;
    float4 dest = tex1.Load(px);
    float srcA = layer.a;
    float dstA = dest.a;
    float3 Cs = (srcA > 0.0) ? clamp(layer.rgb / srcA, 0.0, 1.0) : float3(0.0, 0.0, 0.0);
    Cs = Cs * mult_col;
    Cs = Cs + scr_col - Cs * scr_col;
    float3 Cb = (dstA > 0.0) ? clamp(dest.rgb / dstA, 0.0, 1.0) : float3(0.0, 0.0, 0.0);
    float4 outColor;
    if (color_mode == 1 || color_mode == 2 || (alpha_mode == 0 && color_mode == 0)) {
        float3 srcPremul = Cs * srcA;
        if (color_mode == 0) {
            outColor = float4(srcPremul + dest.rgb * (1.0 - srcA), srcA + dstA * (1.0 - srcA));
        } else if (color_mode == 1) {
            outColor = float4(srcPremul + dest.rgb, dstA);
        } else {
            outColor = float4(srcPremul * dest.rgb + dest.rgb * (1.0 - srcA), dstA);
        }
    } else {
        float p0 = srcA * dstA;
        if (alpha_mode == 3) p0 = min(srcA, dstA);
        else if (alpha_mode == 4) p0 = max(srcA + dstA - 1.0, 0.0);
        float w = (srcA > 0.0) ? p0 / srcA : 0.0;
        float3 mixed = (1.0 - w) * Cs + w * blendColor3(color_mode, Cb, Cs);
        float Fa = 1.0;
        float Fb = 1.0 - srcA;
        if (alpha_mode == 1) { Fa = dstA; Fb = 1.0 - srcA; }
        else if (alpha_mode == 2) { Fa = 0.0; Fb = 1.0 - srcA; }
        else if (alpha_mode == 3) { Fa = 1.0; Fb = (dstA <= 0.0 || srcA >= dstA) ? 0.0 : 1.0 - srcA / dstA; }
        else if (alpha_mode == 4) { Fa = 1.0; Fb = (dstA <= 0.0) ? 0.0 : min(1.0, (1.0 - srcA) / dstA); }
        outColor = float4(srcA * Fa * mixed + dstA * Fb * Cb, srcA * Fa + dstA * Fb);
    }
    return clamp(outColor, 0.0, 1.0);
}

struct LineVSIn {
    float4 seg : TEXCOORD0;
    uint vid   : SV_VertexID;
};

struct LineVSOut {
    float4 pos    : SV_Position;
    float  across : TEXCOORD0;
};

LineVSOut p2l_line_vs(LineVSIn input) {
    float4 tr = u_v0;
    float2 ts = u_v1.xy;
    float width_px = u_v1.z;
    float2 corner = float2(float(input.vid & 1u), (input.vid >= 2u) ? 1.0 : -1.0);
    float2 pa = float2(tr.x * input.seg.x + tr.y, tr.z * input.seg.y + tr.w);
    float2 pb = float2(tr.x * input.seg.z + tr.y, tr.z * input.seg.w + tr.w);
    float2 along = pb - pa;
    float span = max(length(along), 1e-4);
    float2 dir = along / span;
    float2 normal = float2(-dir.y, dir.x);
    float reach = width_px * 0.5 + 1.0;
    float2 p = lerp(pa, pb, corner.x) + normal * (corner.y * reach) + dir * ((corner.x * 2.0 - 1.0) * 0.5);
    LineVSOut o;
    o.across = corner.y * reach;
    o.pos = float4(p.x / ts.x * 2.0 - 1.0, 1.0 - p.y / ts.y * 2.0, 0.0, 1.0);
    return o;
}

float4 p2l_line_fs(LineVSOut input) : SV_Target0 {
    float width_px = u_v1.z;
    float once_flag = u_v1.w;
    float cov = clamp(width_px * 0.5 + 0.5 - abs(input.across), 0.0, 1.0);
    if (cov <= 0.0 || (once_flag > 0.0 && cov < 0.5)) discard;
    return u_v2 * cov;
}

struct PointVSIn {
    float2 center : TEXCOORD0;
    uint vid      : SV_VertexID;
};

struct PointVSOut {
    float4 pos    : SV_Position;
    float2 offset : TEXCOORD0;
};

PointVSOut p2l_point_vs(PointVSIn input) {
    float4 tr = u_v0;
    float2 ts = u_v1.xy;
    float radius_px = u_v1.z;
    float2 corner = float2(float(input.vid & 1u), float((input.vid >> 1u) & 1u));
    float2 pc = float2(tr.x * input.center.x + tr.y, tr.z * input.center.y + tr.w);
    float extent = radius_px + 1.0;
    float2 off = (corner * 2.0 - 1.0) * extent;
    float2 p = pc + off;
    PointVSOut o;
    o.offset = off;
    o.pos = float4(p.x / ts.x * 2.0 - 1.0, 1.0 - p.y / ts.y * 2.0, 0.0, 1.0);
    return o;
}

float4 p2l_point_fs(PointVSOut input) : SV_Target0 {
    float radius_px = u_v1.z;
    float ring_px = u_v1.w;
    float once_flag = u_v4.x;
    float d = length(input.offset);
    float outside = clamp(d - radius_px + 0.5, 0.0, 1.0);
    float inside = (ring_px > 0.0) ? clamp(d - (radius_px - ring_px) + 0.5, 0.0, 1.0) : 0.0;
    float4 col = lerp(u_v2, u_v3, inside);
    float cov = 1.0 - outside;
    if (cov <= 0.0 || (once_flag > 0.0 && cov < 0.5)) discard;
    return col * cov;
}

float4 p2l_downsample_fs(FullOut input) : SV_Target0 {
    float2 uv = (floor(input.pos.xy) * 2.0 + 1.0) * u_v0.xy;
    return tex0.Sample(sampLinear, uv);
}
"#;

// Thin COM wrappers for our D3D12 vtables
unsafe fn heap_cpu_start(heap: *mut c_void) -> D3D12_CPU_DESCRIPTOR_HANDLE {
    let mut out = D3D12_CPU_DESCRIPTOR_HANDLE { ptr: 0 };
    let f: unsafe extern "system" fn(
        *mut c_void,
        *mut D3D12_CPU_DESCRIPTOR_HANDLE,
    ) -> *mut D3D12_CPU_DESCRIPTOR_HANDLE = std::mem::transmute(vtable_slot(heap, 9));
    f(heap, &mut out);
    out
}

unsafe fn heap_gpu_start(heap: *mut c_void) -> D3D12_GPU_DESCRIPTOR_HANDLE {
    let mut out = D3D12_GPU_DESCRIPTOR_HANDLE { ptr: 0 };
    let f: unsafe extern "system" fn(
        *mut c_void,
        *mut D3D12_GPU_DESCRIPTOR_HANDLE,
    ) -> *mut D3D12_GPU_DESCRIPTOR_HANDLE = std::mem::transmute(vtable_slot(heap, 10));
    f(heap, &mut out);
    out
}

unsafe fn res_map(res: *mut c_void) -> Option<*mut u8> {
    let f: unsafe extern "system" fn(*mut c_void, u32, *const c_void, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(res, 8));
    let mut ptr_out: *mut c_void = ptr::null_mut();
    if f(res, 0, ptr::null(), &mut ptr_out) == 0 && !ptr_out.is_null() {
        Some(ptr_out as *mut u8)
    } else {
        None
    }
}

unsafe fn res_unmap(res: *mut c_void) {
    let f: unsafe extern "system" fn(*mut c_void, u32, *const c_void) =
        std::mem::transmute(vtable_slot(res, 9));
    f(res, 0, ptr::null());
}

unsafe fn res_gpu_va(res: *mut c_void) -> u64 {
    let f: unsafe extern "system" fn(*mut c_void) -> u64 =
        std::mem::transmute(vtable_slot(res, 11));
    f(res)
}

unsafe fn blob_bytes(blob: *mut c_void) -> (*const c_void, usize) {
    let ptr_f: unsafe extern "system" fn(*mut c_void) -> *mut c_void =
        std::mem::transmute(vtable_slot(blob, 3));
    let len_f: unsafe extern "system" fn(*mut c_void) -> usize =
        std::mem::transmute(vtable_slot(blob, 4));
    (ptr_f(blob) as *const c_void, len_f(blob))
}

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
    vs_line: Vec<u8>,
    ps_line: Vec<u8>,
    vs_point: Vec<u8>,
    ps_point: Vec<u8>,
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

            // Compile HLSL shaders via inbox `d3dcompiler_47.dll`.
            let d3dc = LoadLibraryA(c"d3dcompiler_47.dll".as_ptr());
            if d3dc.is_null() {
                com_release(queue);
                com_release(device);
                return Err("d3dcompiler_47.dll unavailable on this Windows system".to_string());
            }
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
                    let msg = if !err_blob.is_null() {
                        let (p, n) = blob_bytes(err_blob);
                        let s = String::from_utf8_lossy(std::slice::from_raw_parts(p as *const u8, n))
                            .into_owned();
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
                let vec = std::slice::from_raw_parts(p as *const u8, n).to_vec();
                com_release(code_blob);
                Ok(vec)
            };

            let vs_mesh = compile_hlsl(c"p2l_mesh_vs", c"vs_5_0")?;
            let ps_mesh = compile_hlsl(c"p2l_mesh_fs", c"ps_5_0")?;
            let vs_full = compile_hlsl(c"p2l_fullscreen_vs", c"vs_5_0")?;
            let ps_comp = compile_hlsl(c"p2l_composite_fs", c"ps_5_0")?;
            let vs_line = compile_hlsl(c"p2l_line_vs", c"vs_5_0")?;
            let ps_line = compile_hlsl(c"p2l_line_fs", c"ps_5_0")?;
            let vs_point = compile_hlsl(c"p2l_point_vs", c"vs_5_0")?;
            let ps_point = compile_hlsl(c"p2l_point_fs", c"ps_5_0")?;
            let ps_down = compile_hlsl(c"p2l_downsample_fs", c"ps_5_0")?;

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
                vs_line,
                ps_line,
                vs_point,
                ps_point,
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

    unsafe fn wait_idle(&mut self) {
        if self.is_device_removed() {
            return;
        }
        let v = self.signal_queue();
        self.wait_fence(v);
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
    unsafe fn retire_resource_at(&mut self, res: *mut c_void, fv: u64) {
        if !res.is_null() {
            self.retired.push((fv, res));
        }
    }

    #[inline]
    fn retire_cpu_srv_at(&mut self, slot: u32, fv: u64) {
        self.retired_cpu_srvs.push((fv, slot));
    }

    #[inline]
    fn retire_rtv_at(&mut self, slot: u32, fv: u64) {
        self.retired_rtvs.push((fv, slot));
    }

    #[inline]
    fn retire_dsv_at(&mut self, slot: u32, fv: u64) {
        self.retired_dsvs.push((fv, slot));
    }

    unsafe fn alloc_mesh_slice(&mut self, byte_len: usize) -> Option<MeshAlloc> {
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
    fn retire_mesh_alloc(&mut self, alloc: MeshAlloc, last_draw_fence: u64) {
        if alloc.is_some() {
            let fv = self.pending_retire_fence().max(last_draw_fence);
            self.retired_mesh_allocs.push((fv, alloc));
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
        let reset_cl: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.cmd_list, 10));
        if reset_cl(self.cmd_list, alloc, ptr::null_mut()) < 0 {
            return None;
        }
        self.recording_cmd_list = true;
        self.current_cmd_srv_used = 0;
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
        if self.current_cmd_srv_used > 0 {
            self.ring_in_flight.push_back((fv, self.current_cmd_srv_used));
            self.ring_in_flight_slots += self.current_cmd_srv_used;
            self.current_cmd_srv_used = 0;
        }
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

    unsafe fn upload_cbv<T: Copy>(&mut self, val: &T) -> Option<u64> {
        let bytes = std::mem::size_of::<T>();
        let (_, dst, va, _) = self.alloc_upload_raw(bytes, 256)?;
        ptr::copy_nonoverlapping(val as *const T as *const u8, dst, bytes);
        Some(va)
    }

    unsafe fn upload_slice(&mut self, data: &[u8], align: usize) -> Option<u64> {
        let (_, dst, va, _) = self.alloc_upload_raw(data.len(), align)?;
        if !data.is_empty() {
            ptr::copy_nonoverlapping(data.as_ptr(), dst, data.len());
        }
        Some(va)
    }

    unsafe fn create_committed_buffer(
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

    unsafe fn create_committed_tex2d(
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

    unsafe fn supports_msaa(&self, format: u32, samples: u32) -> bool {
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
        // D3D12_FEATURE_MULTISAMPLE_QUALITY_LEVELS = 1
        check_f(
            self.device,
            1,
            &mut data as *mut _ as *mut c_void,
            std::mem::size_of::<D3D12_FEATURE_DATA_MULTISAMPLE_QUALITY_LEVELS>() as u32,
        ) == 0
            && data.NumQualityLevels > 0
    }

    unsafe fn alloc_cpu_srv(&mut self, res: *mut c_void, format: u32, mips: u32) -> u32 {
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

    unsafe fn alloc_rtv(&mut self, res: *mut c_void) -> u32 {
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

    unsafe fn alloc_dsv(&mut self, res: *mut c_void) -> u32 {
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

    unsafe fn stage_srv_triple(&mut self, s0: u32, s1: u32, s2: u32) -> D3D12_GPU_DESCRIPTOR_HANDLE {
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
    unsafe fn sampler_gpu_handle(&self, tex: &D3dTextureEntry, nearest_mag: bool) -> D3D12_GPU_DESCRIPTOR_HANDLE {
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
        let (vs, ps) = match key.program {
            0 => (&self.vs_mesh, &self.ps_mesh),
            1 => (&self.vs_full, &self.ps_comp),
            2 => (&self.vs_line, &self.ps_line),
            3 => (&self.vs_point, &self.ps_point),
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
        let line_inputs = [D3D12_INPUT_ELEMENT_DESC {
            SemanticName: c"TEXCOORD".as_ptr(),
            SemanticIndex: 0,
            Format: DXGI_FORMAT_R32G32B32A32_FLOAT,
            InputSlot: 0,
            AlignedByteOffset: 0,
            InputSlotClass: 1, // PER_INSTANCE_DATA
            InstanceDataStepRate: 1,
        }];
        let point_inputs = [D3D12_INPUT_ELEMENT_DESC {
            SemanticName: c"TEXCOORD".as_ptr(),
            SemanticIndex: 0,
            Format: DXGI_FORMAT_R32G32_FLOAT,
            InputSlot: 0,
            AlignedByteOffset: 0,
            InputSlotClass: 1, // PER_INSTANCE_DATA
            InstanceDataStepRate: 1,
        }];
        let input_layout = match key.program {
            0 => D3D12_INPUT_LAYOUT_DESC {
                pInputElementDescs: mesh_inputs.as_ptr(),
                NumElements: 2,
            },
            2 => D3D12_INPUT_LAYOUT_DESC {
                pInputElementDescs: line_inputs.as_ptr(),
                NumElements: 1,
            },
            3 => D3D12_INPUT_LAYOUT_DESC {
                pInputElementDescs: point_inputs.as_ptr(),
                NumElements: 1,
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
                2 => (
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
                3 => (
                    1,
                    0xff,
                    0xff,
                    D3D12_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 6, // INVERT
                        StencilFunc: 8,   // ALWAYS
                    },
                ),
                4 => (
                    1,
                    0xff,
                    0xff,
                    D3D12_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 2, // ZERO
                        StencilDepthFailOp: 2,
                        StencilPassOp: 2, // ZERO
                        StencilFunc: 6,   // NOT_EQUAL
                    },
                ),
                _ => (
                    1,
                    0xff,
                    0xff,
                    D3D12_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 4, // INCR_SAT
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

    unsafe fn ensure_offscreen_d3d(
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

    unsafe fn make_new_offscreen(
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

    unsafe fn ensure_snapshot_d3d(&mut self, w: u32, h: u32) -> Option<u32> {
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

    unsafe fn release_target_resources(&mut self, target: &mut D3d12Target) {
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

impl GpuBackend for D3d12Backend {
    type Target = D3d12Target;

    fn backend_kind(&self) -> i32 {
        BACKEND_D3D12
    }

    fn adapter_name_cstr(&self) -> &CStr {
        &self.adapter_name
    }

    fn upload_texture(&mut self, mips: &[MipLevel<'_>], filtering: i32) -> Option<u32> {
        let first = mips.first()?;
        if first.width == 0 || first.height == 0 {
            return None;
        }
        unsafe {
            self.reclaim_completed();
            let tex = self.create_committed_tex2d(
                first.width,
                first.height,
                mips.len() as u16,
                1,
                DXGI_FORMAT_B8G8R8A8_UNORM,
                D3D12_RESOURCE_FLAG_NONE,
                D3D12_RESOURCE_STATE_COPY_DEST,
                None,
            )?;

            let Some(alloc_idx) = self.begin_cmd_list() else {
                com_release(tex);
                return None;
            };
            let copy_tex: unsafe extern "system" fn(
                *mut c_void,
                *const D3D12_TEXTURE_COPY_LOCATION,
                u32,
                u32,
                u32,
                *const D3D12_TEXTURE_COPY_LOCATION,
                *const D3D12_BOX,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 16));

            for (level, mip) in mips.iter().enumerate() {
                let row_bytes = (mip.width as usize) * 4;
                let row_pitch = (row_bytes + 255) & !255;
                let total_upload = row_pitch * (mip.height as usize);
                let Some((up_res, up_ptr, _, up_off)) = self.alloc_upload_raw(total_upload, 512)
                else {
                    let _ = self.submit_cmd_list(alloc_idx);
                    com_release(tex);
                    return None;
                };
                for r in 0..mip.height as usize {
                    let dst_row = up_ptr.add(r * row_pitch);
                    if mip.bgra_premul.len() >= (r + 1) * row_bytes {
                        ptr::copy_nonoverlapping(
                            mip.bgra_premul.as_ptr().add(r * row_bytes),
                            dst_row,
                            row_bytes,
                        );
                    } else {
                        ptr::write_bytes(dst_row, 0, row_bytes);
                    }
                }
                let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                    pResource: tex,
                    Type: 0,
                    u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                        SubresourceIndex: level as u32,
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
                                Width: mip.width,
                                Height: mip.height,
                                Depth: 1,
                                RowPitch: row_pitch as u32,
                            },
                        },
                    },
                };
                copy_tex(self.cmd_list, &dst_loc, 0, 0, 0, &src_loc, ptr::null());
            }

            self.emit_barrier(
                tex,
                D3D12_RESOURCE_STATE_COPY_DEST,
                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
            );
            let _ = self.submit_cmd_list(alloc_idx);

            let srv_slot = self.alloc_cpu_srv(tex, DXGI_FORMAT_B8G8R8A8_UNORM, mips.len() as u32);
            let id = self.next_tex_id;
            self.next_tex_id = self.next_tex_id.checked_add(1)?;
            self.textures.insert(
                id,
                D3dTextureEntry {
                    resource: tex,
                    srv_slot,
                    width: first.width,
                    height: first.height,
                    mipmapped: mips.len() > 1,
                    filtering,
                },
            );
            Some(id)
        }
    }

    fn update_texture(
        &mut self,
        tex_id: u32,
        x: u32,
        y: u32,
        w: u32,
        h: u32,
        bgra_premul: &[u8],
    ) -> bool {
        let Some(entry) = self.textures.get(&tex_id) else { return false };
        if w == 0 || h == 0 || x + w > entry.width || y + h > entry.height {
            return false;
        }
        let row_bytes = (w as usize) * 4;
        if bgra_premul.len() < row_bytes * (h as usize) {
            return false;
        }
        let tex_res = entry.resource;
        unsafe {
            self.reclaim_completed();
            let row_pitch = (row_bytes + 255) & !255;
            let total_upload = row_pitch * (h as usize);
            let Some((up_res, up_ptr, _, up_off)) = self.alloc_upload_raw(total_upload, 512) else {
                return false;
            };
            for r in 0..h as usize {
                ptr::copy_nonoverlapping(
                    bgra_premul.as_ptr().add(r * row_bytes),
                    up_ptr.add(r * row_pitch),
                    row_bytes,
                );
            }
            let Some(alloc_idx) = self.begin_cmd_list() else { return false };
            self.emit_barrier(
                tex_res,
                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                D3D12_RESOURCE_STATE_COPY_DEST,
            );
            let copy_tex: unsafe extern "system" fn(
                *mut c_void,
                *const D3D12_TEXTURE_COPY_LOCATION,
                u32,
                u32,
                u32,
                *const D3D12_TEXTURE_COPY_LOCATION,
                *const D3D12_BOX,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 16));
            let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                pResource: tex_res,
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
                            Width: w,
                            Height: h,
                            Depth: 1,
                            RowPitch: row_pitch as u32,
                        },
                    },
                },
            };
            copy_tex(self.cmd_list, &dst_loc, x, y, 0, &src_loc, ptr::null());
            self.emit_barrier(
                tex_res,
                D3D12_RESOURCE_STATE_COPY_DEST,
                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
            );
            let _ = self.submit_cmd_list(alloc_idx);
        }
        true
    }

    fn set_texture_filtering(&mut self, tex_id: u32, filtering: i32) -> bool {
        let Some(entry) = self.textures.get_mut(&tex_id) else { return false };
        entry.filtering = filtering;
        true
    }

    fn free_texture(&mut self, tex_id: u32) {
        if let Some(entry) = self.textures.remove(&tex_id) {
            let fv = self.pending_retire_fence();
            self.retire_cpu_srv_at(entry.srv_slot, fv);
            unsafe { self.retire_resource_at(entry.resource, fv) };
        }
    }

    fn sync_mesh(
        &mut self,
        mesh_id: u32,
        positions: Option<&[f32]>,
        uvs: Option<&[f32]>,
        indices: Option<&[u32]>,
    ) -> bool {
        if mesh_id == 0 {
            return false;
        }
        unsafe {
            if self.is_device_removed() {
                return false;
            }
            self.reclaim_completed();
            let done = self.fence_completed();
            let existing_idle = self
                .meshes
                .get(&mesh_id)
                .is_some_and(|m| m.last_draw_fence <= done);

            let mut new_pos: Option<(MeshAlloc, u32)> = None;
            let mut pos_in_place: Option<u32> = None;
            if let Some(p) = positions {
                let bytes = std::slice::from_raw_parts(p.as_ptr() as *const u8, p.len() * 4);
                let wrote_existing = existing_idle
                    && self
                        .meshes
                        .get(&mesh_id)
                        .is_some_and(|m| m.pos.try_write_in_place(bytes));
                if wrote_existing {
                    pos_in_place = Some(bytes.len() as u32);
                } else {
                    let Some(alloc) = self.alloc_mesh_slice(bytes.len()) else {
                        return false;
                    };
                    let _ = alloc.try_write_in_place(bytes);
                    new_pos = Some((alloc, bytes.len() as u32));
                }
            }

            let mut new_uv: Option<(MeshAlloc, u32)> = None;
            let mut uv_in_place: Option<u32> = None;
            if let Some(u) = uvs {
                let bytes = std::slice::from_raw_parts(u.as_ptr() as *const u8, u.len() * 4);
                let wrote_existing = existing_idle
                    && self
                        .meshes
                        .get(&mesh_id)
                        .is_some_and(|m| m.uv.try_write_in_place(bytes));
                if wrote_existing {
                    uv_in_place = Some(bytes.len() as u32);
                } else {
                    let Some(alloc) = self.alloc_mesh_slice(bytes.len()) else {
                        if let Some((a, _)) = new_pos {
                            self.retire_mesh_alloc(a, 0);
                        }
                        return false;
                    };
                    let _ = alloc.try_write_in_place(bytes);
                    new_uv = Some((alloc, bytes.len() as u32));
                }
            }

            let mut new_idx: Option<(MeshAlloc, u32, u32)> = None;
            let mut idx_in_place: Option<(u32, u32)> = None;
            if let Some(idx) = indices {
                let bytes = std::slice::from_raw_parts(idx.as_ptr() as *const u8, idx.len() * 4);
                let wrote_existing = existing_idle
                    && self
                        .meshes
                        .get(&mesh_id)
                        .is_some_and(|m| m.idx.try_write_in_place(bytes));
                if wrote_existing {
                    idx_in_place = Some((bytes.len() as u32, idx.len() as u32));
                } else {
                    let Some(alloc) = self.alloc_mesh_slice(bytes.len()) else {
                        if let Some((a, _)) = new_pos {
                            self.retire_mesh_alloc(a, 0);
                        }
                        if let Some((a, _)) = new_uv {
                            self.retire_mesh_alloc(a, 0);
                        }
                        return false;
                    };
                    let _ = alloc.try_write_in_place(bytes);
                    new_idx = Some((alloc, bytes.len() as u32, idx.len() as u32));
                }
            }

            let mut to_retire: Vec<(MeshAlloc, u64)> = Vec::new();
            let entry = self.meshes.entry(mesh_id).or_default();
            let last_fv = entry.last_draw_fence;
            if let Some(nb) = pos_in_place {
                entry.pos_bytes = nb;
            } else if let Some((alloc, nb)) = new_pos {
                if entry.pos.is_some() {
                    to_retire.push((entry.pos, last_fv));
                }
                entry.pos = alloc;
                entry.pos_bytes = nb;
            }
            if let Some(nb) = uv_in_place {
                entry.uv_bytes = nb;
            } else if let Some((alloc, nb)) = new_uv {
                if entry.uv.is_some() {
                    to_retire.push((entry.uv, last_fv));
                }
                entry.uv = alloc;
                entry.uv_bytes = nb;
            }
            if let Some((nb, count)) = idx_in_place {
                entry.idx_bytes = nb;
                entry.idx_count = count;
            } else if let Some((alloc, nb, count)) = new_idx {
                if entry.idx.is_some() {
                    to_retire.push((entry.idx, last_fv));
                }
                entry.idx = alloc;
                entry.idx_bytes = nb;
                entry.idx_count = count;
            }
            for (old, fv) in to_retire {
                self.retire_mesh_alloc(old, fv);
            }
        }
        true
    }

    fn free_mesh(&mut self, mesh_id: u32) {
        if let Some(m) = self.meshes.remove(&mesh_id) {
            self.retire_mesh_alloc(m.pos, m.last_draw_fence);
            self.retire_mesh_alloc(m.uv, m.last_draw_fence);
            self.retire_mesh_alloc(m.idx, m.last_draw_fence);
        }
    }

    fn create_target(&mut self) -> Option<Self::Target> {
        Some(D3d12Target {
            capacity_width: 0,
            capacity_height: 0,
            effective_samples: 1,
            effective_scale: 1,
            resolve_res: ptr::null_mut(),
            resolve_rtv_slot: None,
            external_state: D3D12_RESOURCE_STATE_COMMON,
            msaa_res: ptr::null_mut(),
            msaa_rtv_slot: None,
            ssaa_res: ptr::null_mut(),
            ssaa_rtv_slot: None,
            ssaa_srv_slot: None,
            ds_res: ptr::null_mut(),
            dsv_slot: None,
        })
    }

    fn ensure_target(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        samples: u32,
        scale: u32,
    ) -> Option<TargetInfo> {
        if unsafe { self.is_device_removed() } {
            return None;
        }
        let w = width.max(1);
        let h = height.max(1);
        let cap_w = ((w.max(target.capacity_width) + 63) / 64) * 64;
        let cap_h = ((h.max(target.capacity_height) + 63) / 64) * 64;

        let eff_scale = if scale >= 2 && cap_w <= 8192 && cap_h <= 8192 { 2 } else { 1 };
        let eff_samples = unsafe {
            if eff_scale > 1 || samples <= 1 {
                1
            } else if samples >= 8
                && self.supports_msaa(DXGI_FORMAT_R8G8B8A8_UNORM, 8)
                && self.supports_msaa(DXGI_FORMAT_D24_UNORM_S8_UINT, 8)
            {
                8
            } else if samples >= 4
                && self.supports_msaa(DXGI_FORMAT_R8G8B8A8_UNORM, 4)
                && self.supports_msaa(DXGI_FORMAT_D24_UNORM_S8_UINT, 4)
            {
                4
            } else {
                1
            }
        };

        let needs_rebuild = target.resolve_res.is_null()
            || cap_w != target.capacity_width
            || cap_h != target.capacity_height
            || eff_samples != target.effective_samples
            || eff_scale != target.effective_scale;

        if needs_rebuild {
            unsafe {
                self.reclaim_completed();
                self.release_target_resources(target);
                let col_clear = D3D12_CLEAR_VALUE {
                    Format: DXGI_FORMAT_R8G8B8A8_UNORM,
                    Value: D3D12_CLEAR_VALUE_UNION { Color: [0.0; 4] },
                };
                let resolve_res = self.create_committed_tex2d(
                    cap_w,
                    cap_h,
                    1,
                    1,
                    DXGI_FORMAT_R8G8B8A8_UNORM,
                    D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET
                        | D3D12_RESOURCE_FLAG_ALLOW_SIMULTANEOUS_ACCESS,
                    D3D12_RESOURCE_STATE_COMMON,
                    Some(col_clear),
                )?;
                target.resolve_res = resolve_res;
                target.resolve_rtv_slot = Some(self.alloc_rtv(resolve_res));
                target.external_state = D3D12_RESOURCE_STATE_COMMON;

                let draw_w = cap_w * eff_scale;
                let draw_h = cap_h * eff_scale;
                if eff_samples > 1 {
                    let Some(msaa_res) = self.create_committed_tex2d(
                        draw_w,
                        draw_h,
                        1,
                        eff_samples,
                        DXGI_FORMAT_R8G8B8A8_UNORM,
                        D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET,
                        D3D12_RESOURCE_STATE_RENDER_TARGET,
                        Some(col_clear),
                    ) else {
                        self.release_target_resources(target);
                        return None;
                    };
                    target.msaa_res = msaa_res;
                    target.msaa_rtv_slot = Some(self.alloc_rtv(msaa_res));
                } else if eff_scale > 1 {
                    let Some(ssaa_res) = self.create_committed_tex2d(
                        draw_w,
                        draw_h,
                        1,
                        1,
                        DXGI_FORMAT_R8G8B8A8_UNORM,
                        D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET,
                        D3D12_RESOURCE_STATE_RENDER_TARGET,
                        Some(col_clear),
                    ) else {
                        self.release_target_resources(target);
                        return None;
                    };
                    target.ssaa_res = ssaa_res;
                    target.ssaa_rtv_slot = Some(self.alloc_rtv(ssaa_res));
                    target.ssaa_srv_slot =
                        Some(self.alloc_cpu_srv(ssaa_res, DXGI_FORMAT_R8G8B8A8_UNORM, 1));
                }

                let ds_clear = D3D12_CLEAR_VALUE {
                    Format: DXGI_FORMAT_D24_UNORM_S8_UINT,
                    Value: D3D12_CLEAR_VALUE_UNION {
                        DepthStencil: D3D12_DEPTH_STENCIL_VALUE {
                            Depth: 1.0,
                            Stencil: 0,
                        },
                    },
                };
                let Some(ds_res) = self.create_committed_tex2d(
                    draw_w,
                    draw_h,
                    1,
                    eff_samples,
                    DXGI_FORMAT_D24_UNORM_S8_UINT,
                    D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL,
                    D3D12_RESOURCE_STATE_DEPTH_WRITE,
                    Some(ds_clear),
                ) else {
                    self.release_target_resources(target);
                    return None;
                };
                target.ds_res = ds_res;
                target.dsv_slot = Some(self.alloc_dsv(ds_res));
                target.capacity_width = cap_w;
                target.capacity_height = cap_h;
                target.effective_samples = eff_samples;
                target.effective_scale = eff_scale;
            }
        }

        Some(TargetInfo {
            native_texture: target.resolve_res as u64,
            capacity_width: target.capacity_width,
            capacity_height: target.capacity_height,
            native_format: DXGI_FORMAT_R8G8B8A8_UNORM as i32,
            effective_samples: target.effective_samples,
            effective_scale: target.effective_scale,
        })
    }

    fn notify_target_state(&mut self, target: &mut Self::Target, native_state: u32) {
        target.external_state = native_state;
    }

    fn read_target_pixels(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        out_rgba_premul: &mut [u8],
    ) -> bool {
        let w = width as usize;
        let h = height as usize;
        if target.resolve_res.is_null()
            || w == 0
            || h == 0
            || width > target.capacity_width
            || height > target.capacity_height
            || out_rgba_premul.len() < w * h * 4
        {
            return false;
        }
        unsafe {
            if self.is_device_removed() {
                return false;
            }
            let ext_state = target.external_state;
            let row_bytes = w * 4;
            let row_pitch = (row_bytes + 255) & !255;
            let total = row_pitch * h;
            let Some(rb_buf) = self.create_committed_buffer(total as u64, D3D12_HEAP_TYPE_READBACK)
            else {
                return false;
            };
            let Some(alloc_idx) = self.begin_cmd_list() else {
                com_release(rb_buf);
                return false;
            };
            self.emit_barrier(
                target.resolve_res,
                ext_state,
                D3D12_RESOURCE_STATE_COPY_SOURCE,
            );
            let copy_tex: unsafe extern "system" fn(
                *mut c_void,
                *const D3D12_TEXTURE_COPY_LOCATION,
                u32,
                u32,
                u32,
                *const D3D12_TEXTURE_COPY_LOCATION,
                *const D3D12_BOX,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 16));
            let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                pResource: rb_buf,
                Type: 1,
                u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                    PlacedFootprint: D3D12_PLACED_SUBRESOURCE_FOOTPRINT {
                        Offset: 0,
                        Footprint: D3D12_SUBRESOURCE_FOOTPRINT {
                            Format: DXGI_FORMAT_R8G8B8A8_UNORM,
                            Width: width,
                            Height: height,
                            Depth: 1,
                            RowPitch: row_pitch as u32,
                        },
                    },
                },
            };
            let src_loc = D3D12_TEXTURE_COPY_LOCATION {
                pResource: target.resolve_res,
                Type: 0,
                u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                    SubresourceIndex: 0,
                },
            };
            let src_box = D3D12_BOX {
                left: 0,
                top: 0,
                front: 0,
                right: width,
                bottom: height,
                back: 1,
            };
            copy_tex(self.cmd_list, &dst_loc, 0, 0, 0, &src_loc, &src_box);
            self.emit_barrier(
                target.resolve_res,
                D3D12_RESOURCE_STATE_COPY_SOURCE,
                ext_state,
            );
            let fv = self.submit_cmd_list(alloc_idx);
            self.wait_fence(fv);
            let ok = if !self.is_device_removed() {
                if let Some(ptr_rb) = res_map(rb_buf) {
                    for r in 0..h {
                        ptr::copy_nonoverlapping(
                            ptr_rb.add(r * row_pitch),
                            out_rgba_premul.as_mut_ptr().add(r * row_bytes),
                            row_bytes,
                        );
                    }
                    res_unmap(rb_buf);
                    true
                } else {
                    false
                }
            } else {
                false
            };
            com_release(rb_buf);
            ok
        }
    }

    fn destroy_target(&mut self, mut target: Self::Target) {
        unsafe { self.release_target_resources(&mut target) };
    }

    fn execute_frame(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        scratch: &FrameScratch,
        ops: &[LowOp],
    ) -> bool {
        if target.resolve_res.is_null() {
            return false;
        }
        let scale = target.effective_scale.max(1);
        let draw_w = width.max(1) * scale;
        let draw_h = height.max(1) * scale;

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
            let upcoming_fence = self.next_fence_val;
            let Some(alloc_idx) = self.begin_cmd_list() else { return false };

            // Function pointers on `ID3D12GraphicsCommandList`
            let set_heaps: unsafe extern "system" fn(*mut c_void, u32, *const *mut c_void) =
                std::mem::transmute(vtable_slot(self.cmd_list, 28));
            let set_root_sig: unsafe extern "system" fn(*mut c_void, *mut c_void) =
                std::mem::transmute(vtable_slot(self.cmd_list, 30));
            let set_root_cbv: unsafe extern "system" fn(*mut c_void, u32, u64) =
                std::mem::transmute(vtable_slot(self.cmd_list, 38));
            let set_root_table: unsafe extern "system" fn(
                *mut c_void,
                u32,
                D3D12_GPU_DESCRIPTOR_HANDLE,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 32));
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
            let clear_rtv: unsafe extern "system" fn(
                *mut c_void,
                D3D12_CPU_DESCRIPTOR_HANDLE,
                *const [f32; 4],
                u32,
                *const D3D12_RECT,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 48));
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
            let resolve_sub: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                *mut c_void,
                u32,
                u32,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 19));
            let copy_tex: unsafe extern "system" fn(
                *mut c_void,
                *const D3D12_TEXTURE_COPY_LOCATION,
                u32,
                u32,
                u32,
                *const D3D12_TEXTURE_COPY_LOCATION,
                *const D3D12_BOX,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 16));

            let heaps = [self.gpu_srv_heap, self.sampler_heap];
            set_heaps(self.cmd_list, 2, heaps.as_ptr());
            set_root_sig(self.cmd_list, self.root_sig);

            let ext_state = target.external_state;
            let mut resolve_state = ext_state;
            if target.effective_samples <= 1 && target.effective_scale == 1 {
                self.emit_barrier(
                    target.resolve_res,
                    ext_state,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                );
                resolve_state = D3D12_RESOURCE_STATE_RENDER_TARGET;
            }

            let vp = D3D12_VIEWPORT {
                TopLeftX: 0.0,
                TopLeftY: 0.0,
                Width: draw_w as f32,
                Height: draw_h as f32,
                MinDepth: 0.0,
                MaxDepth: 1.0,
            };
            set_vp(self.cmd_list, 1, &vp);

            let mut active_pass = PassTarget::Root;
            let mut active_samples: u8 = target.effective_samples.max(1) as u8;
            let mut active_dsv: Option<D3D12_CPU_DESCRIPTOR_HANDLE> = None;

            let bind_pass = |this: &mut Self,
                             pass: PassTarget|
             -> Option<(D3D12_CPU_DESCRIPTOR_HANDLE, Option<D3D12_CPU_DESCRIPTOR_HANDLE>, u8)> {
                match pass {
                    PassTarget::Root => {
                        let rtv_s = if target.effective_samples > 1 {
                            target.msaa_rtv_slot?
                        } else if target.effective_scale > 1 {
                            target.ssaa_rtv_slot?
                        } else {
                            target.resolve_rtv_slot?
                        };
                        let rtv = this.rtv_handle(rtv_s);
                        let dsv = target.dsv_slot.map(|s| this.dsv_handle(s));
                        om_set_rt(
                            this.cmd_list,
                            1,
                            &rtv,
                            0,
                            dsv.as_ref().map_or(ptr::null(), |h| h as *const _),
                        );
                        Some((rtv, dsv, target.effective_samples.max(1) as u8))
                    }
                    PassTarget::Layer(d) => {
                        while this.layers.len() <= d as usize {
                            let created = this.make_new_offscreen(draw_w, draw_h, true)?;
                            this.layers.push(created);
                        }
                        let taken = this.layers.swap_remove(d as usize);
                        let ensured = this.ensure_offscreen_d3d(draw_w, draw_h, true, Some(taken))?;
                        let len = this.layers.len();
                        this.layers.push(ensured);
                        this.layers.swap(d as usize, len);

                        let l = &mut this.layers[d as usize];
                        if l.color_state != D3D12_RESOURCE_STATE_RENDER_TARGET {
                            let prev = l.color_state;
                            let res = l.color_res;
                            l.color_state = D3D12_RESOURCE_STATE_RENDER_TARGET;
                            this.emit_barrier(res, prev, D3D12_RESOURCE_STATE_RENDER_TARGET);
                        }
                        let rtv_s = this.layers[d as usize].rtv_slot;
                        let dsv_s = this.layers[d as usize].dsv_slot;
                        let rtv = this.rtv_handle(rtv_s);
                        let dsv = dsv_s.map(|s| this.dsv_handle(s));
                        om_set_rt(
                            this.cmd_list,
                            1,
                            &rtv,
                            0,
                            dsv.as_ref().map_or(ptr::null(), |h| h as *const _),
                        );
                        Some((rtv, dsv, 1))
                    }
                    PassTarget::Mask => {
                        let prev = this.mask_offscreen.take();
                        let mut m = this.ensure_offscreen_d3d(draw_w, draw_h, false, prev)?;
                        if m.color_state != D3D12_RESOURCE_STATE_RENDER_TARGET {
                            this.emit_barrier(
                                m.color_res,
                                m.color_state,
                                D3D12_RESOURCE_STATE_RENDER_TARGET,
                            );
                            m.color_state = D3D12_RESOURCE_STATE_RENDER_TARGET;
                        }
                        let rtv = this.rtv_handle(m.rtv_slot);
                        this.mask_offscreen = Some(m);
                        om_set_rt(this.cmd_list, 1, &rtv, 0, ptr::null());
                        Some((rtv, None, 1))
                    }
                }
            };

            let zero_rgba = [0.0f32; 4];
            let linear_samp_gpu = D3D12_GPU_DESCRIPTOR_HANDLE {
                ptr: heap_gpu_start(self.sampler_heap).ptr + self.sampler_inc as u64,
            };

            for op in ops {
                match *op {
                    LowOp::BeginPass {
                        pass,
                        clear_color,
                        clear_stencil,
                    } => {
                        active_pass = pass;
                        let Some((rtv, dsv, s)) = bind_pass(self, pass) else {
                            let _ = self.submit_cmd_list(alloc_idx);
                            return false;
                        };
                        active_samples = s;
                        active_dsv = dsv;
                        if let Some(rect) = clear_color {
                            if rect[0] == 0
                                && rect[1] == 0
                                && rect[2] >= draw_w
                                && rect[3] >= draw_h
                            {
                                clear_rtv(self.cmd_list, rtv, &zero_rgba, 0, ptr::null());
                            } else if rect[2] > 0 && rect[3] > 0 {
                                let dr = D3D12_RECT {
                                    left: rect[0] as i32,
                                    top: rect[1] as i32,
                                    right: (rect[0] + rect[2]) as i32,
                                    bottom: (rect[1] + rect[3]) as i32,
                                };
                                clear_rtv(self.cmd_list, rtv, &zero_rgba, 1, &dr);
                            }
                        }
                        if clear_stencil {
                            if let Some(dsv_h) = active_dsv {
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
                        }
                    }
                    LowOp::ClearStencil => {
                        if let Some(dsv_h) = active_dsv {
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
                    }
                    LowOp::DrawTriangles {
                        source,
                        transform,
                        texture_id,
                        shader,
                        blend,
                        multiply,
                        screen,
                        opacity,
                        mask,
                        cull,
                        nearest_mag,
                        stencil,
                        color_write,
                        scissor,
                    } => {
                        let (pos_vbv, uv_vbv, ibv, idx_count) = match source {
                            TriSource::CachedMesh(id) => {
                                let Some(m) = self.meshes.get_mut(&id) else { continue };
                                if m.idx_count == 0
                                    || !m.pos.is_some()
                                    || !m.uv.is_some()
                                    || !m.idx.is_some()
                                {
                                    continue;
                                }
                                m.last_draw_fence = upcoming_fence;
                                (
                                    D3D12_VERTEX_BUFFER_VIEW {
                                        BufferLocation: m.pos.gpu_va(),
                                        SizeInBytes: m.pos_bytes,
                                        StrideInBytes: 8,
                                    },
                                    D3D12_VERTEX_BUFFER_VIEW {
                                        BufferLocation: m.uv.gpu_va(),
                                        SizeInBytes: m.uv_bytes,
                                        StrideInBytes: 8,
                                    },
                                    D3D12_INDEX_BUFFER_VIEW {
                                        BufferLocation: m.idx.gpu_va(),
                                        SizeInBytes: m.idx_bytes,
                                        Format: DXGI_FORMAT_R32_UINT,
                                    },
                                    m.idx_count,
                                )
                            }
                            TriSource::Inline {
                                pos_offset,
                                pos_len,
                                uv_offset,
                                uv_len,
                                idx_offset,
                                idx_len,
                            } => {
                                if idx_len == 0 || pos_len == 0 {
                                    continue;
                                }
                                let pos_bytes = std::slice::from_raw_parts(
                                    scratch.floats[pos_offset..].as_ptr() as *const u8,
                                    pos_len * 4,
                                );
                                let uv_slice = if uv_len > 0 {
                                    &scratch.floats[uv_offset..uv_offset + uv_len]
                                } else {
                                    &scratch.floats[pos_offset..pos_offset + pos_len]
                                };
                                let uv_bytes = std::slice::from_raw_parts(
                                    uv_slice.as_ptr() as *const u8,
                                    uv_slice.len() * 4,
                                );
                                let idx_bytes = std::slice::from_raw_parts(
                                    scratch.indices[idx_offset..].as_ptr() as *const u8,
                                    idx_len * 4,
                                );
                                let (Some(p_va), Some(u_va), Some(i_va)) = (
                                    self.upload_slice(pos_bytes, 16),
                                    self.upload_slice(uv_bytes, 16),
                                    self.upload_slice(idx_bytes, 16),
                                ) else {
                                    continue;
                                };
                                (
                                    D3D12_VERTEX_BUFFER_VIEW {
                                        BufferLocation: p_va,
                                        SizeInBytes: pos_bytes.len() as u32,
                                        StrideInBytes: 8,
                                    },
                                    D3D12_VERTEX_BUFFER_VIEW {
                                        BufferLocation: u_va,
                                        SizeInBytes: uv_bytes.len() as u32,
                                        StrideInBytes: 8,
                                    },
                                    D3D12_INDEX_BUFFER_VIEW {
                                        BufferLocation: i_va,
                                        SizeInBytes: idx_bytes.len() as u32,
                                        Format: DXGI_FORMAT_R32_UINT,
                                    },
                                    idx_len as u32,
                                )
                            }
                        };

                        let (tex_slot, samp_gpu) = if texture_id != 0 {
                            let Some(te) = self.textures.get(&texture_id) else { continue };
                            (te.srv_slot, self.sampler_gpu_handle(te, nearest_mag))
                        } else {
                            (
                                self.dummy_srv_slot,
                                D3D12_GPU_DESCRIPTOR_HANDLE {
                                    ptr: heap_gpu_start(self.sampler_heap).ptr,
                                },
                            )
                        };

                        let mut mask_slot = self.dummy_srv_slot;
                        if !matches!(mask, MaskSampling::None)
                            && !matches!(active_pass, PassTarget::Mask)
                        {
                            if let Some(m) = &mut self.mask_offscreen {
                                if m.color_state != D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE {
                                    let prev = m.color_state;
                                    let res = m.color_res;
                                    m.color_state = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                    self.emit_barrier(
                                        res,
                                        prev,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                }
                            }
                            if let Some(m) = &self.mask_offscreen {
                                mask_slot = m.srv_slot;
                            }
                        }

                        let (shader_kind, solid_rgba, surf_slot, flip_y, h0, h1, h2) = match shader
                        {
                            MeshShaderMode::Textured => (
                                0,
                                [0.0; 4],
                                self.dummy_srv_slot,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::SolidColor(rgba) => (
                                1,
                                rgba,
                                self.dummy_srv_slot,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::MaskAlpha => (
                                2,
                                [0.0; 4],
                                self.dummy_srv_slot,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::DynamicSurface {
                                surface_tex,
                                homography_inv,
                                flip_y,
                            } => {
                                let Some(se) = self.textures.get(&(surface_tex as u32)) else {
                                    continue;
                                };
                                (
                                    3,
                                    [0.0; 4],
                                    se.srv_slot,
                                    if flip_y { 1 } else { 0 },
                                    [
                                        homography_inv[0],
                                        homography_inv[1],
                                        homography_inv[2],
                                        0.0,
                                    ],
                                    [
                                        homography_inv[3],
                                        homography_inv[4],
                                        homography_inv[5],
                                        0.0,
                                    ],
                                    [
                                        homography_inv[6],
                                        homography_inv[7],
                                        homography_inv[8],
                                        0.0,
                                    ],
                                )
                            }
                        };

                        let (st_code, st_ref) = match stencil {
                            StencilMode::Disabled => (0, 0),
                            StencilMode::WriteOne => (1, 1),
                            StencilMode::TestEqualOne => (2, 1),
                            StencilMode::InvertEvenOdd => (3, 0),
                            StencilMode::CoverEvenOddAndZero => (4, 0),
                        };
                        let Some(pso) = self.pso_for(PsoKey {
                            program: 0,
                            samples: active_samples,
                            has_dsv: active_dsv.is_some(),
                            blend: match blend {
                                HwBlend::SourceOver => 1,
                                HwBlend::CubismAdd => 2,
                                HwBlend::CubismMultiply => 3,
                            },
                            cull: match cull {
                                CullMode::None => 0,
                                CullMode::BackCcwFront => 1,
                                CullMode::FrontCwFront => 2,
                            },
                            stencil: st_code,
                            color_write,
                        }) else {
                            continue;
                        };

                        let uni = MeshUniforms {
                            transform,
                            target_size: [draw_w as f32, draw_h as f32],
                            _pad0: [0.0; 2],
                            solid_rgba,
                            mult_opacity: [multiply[0], multiply[1], multiply[2], opacity],
                            screen_flags: [
                                screen[0],
                                screen[1],
                                screen[2],
                                match mask {
                                    MaskSampling::None => 0.0,
                                    MaskSampling::Normal => 1.0,
                                    MaskSampling::Inverted => 2.0,
                                },
                            ],
                            shader_kind,
                            flip_y,
                            _pad1: 0,
                            _pad2: 0,
                            homog_row0: h0,
                            homog_row1: h1,
                            homog_row2: h2,
                        };
                        let Some(cbv_va) = self.upload_cbv(&uni) else { continue };
                        let srv_gpu = self.stage_srv_triple(tex_slot, mask_slot, surf_slot);

                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        if st_code != 0 {
                            set_st_ref(self.cmd_list, st_ref);
                        }
                        let dr = D3D12_RECT {
                            left: scissor[0] as i32,
                            top: scissor[1] as i32,
                            right: (scissor[0] + scissor[2]) as i32,
                            bottom: (scissor[1] + scissor[3]) as i32,
                        };
                        set_sc(self.cmd_list, 1, &dr);
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        set_root_table(self.cmd_list, 1, srv_gpu);
                        set_root_table(self.cmd_list, 2, samp_gpu);
                        let vbvs = [pos_vbv, uv_vbv];
                        set_vb(self.cmd_list, 0, 2, vbvs.as_ptr());
                        set_ib(self.cmd_list, &ibv);
                        draw_idx(self.cmd_list, idx_count, 1, 0, 0, 0);
                    }
                    LowOp::CompositeLayer {
                        src_depth,
                        dst,
                        scissor,
                        color_mode,
                        alpha_mode,
                        opacity,
                        multiply,
                        screen,
                        mask,
                    } => {
                        if src_depth as usize >= self.layers.len()
                            || scissor[2] == 0
                            || scissor[3] == 0
                        {
                            continue;
                        }
                        let Some(snap_srv_slot) = self.ensure_snapshot_d3d(draw_w, draw_h) else {
                            continue;
                        };

                        // Transition source layer -> PIXEL_SHADER_RESOURCE
                        if self.layers[src_depth as usize].color_state
                            != D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE
                        {
                            let prev = self.layers[src_depth as usize].color_state;
                            let res = self.layers[src_depth as usize].color_res;
                            self.layers[src_depth as usize].color_state =
                                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                            self.emit_barrier(
                                res,
                                prev,
                                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                            );
                        }
                        let src_srv_slot = self.layers[src_depth as usize].srv_slot;

                        // Copy or MSAA-resolve `dst` into `snapshot_res`. Note that D3D12's
                        // `ResolveSubresource` requires identical source & destination dimensions,
                        // whereas `msaa_res` is rounded to 64px (`capacity_width x capacity_height`)
                        // and `snapshot_res` tracks high-water `draw_w x draw_h` — so MSAA resolves
                        // into same-sized `target.resolve_res` first, then copies the clamped scissor
                        // sub-box into `self.snapshot_res`.
                        match dst {
                            PassTarget::Root if target.effective_samples > 1 => {
                                let max_w = target.capacity_width.min(self.snapshot_w);
                                let max_h = target.capacity_height.min(self.snapshot_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                self.emit_barrier(
                                    target.msaa_res,
                                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                                    D3D12_RESOURCE_STATE_RESOLVE_SOURCE,
                                );
                                self.emit_barrier(
                                    target.resolve_res,
                                    resolve_state,
                                    D3D12_RESOURCE_STATE_RESOLVE_DEST,
                                );
                                resolve_sub(
                                    self.cmd_list,
                                    target.resolve_res,
                                    0,
                                    target.msaa_res,
                                    0,
                                    DXGI_FORMAT_R8G8B8A8_UNORM,
                                );
                                self.emit_barrier(
                                    target.msaa_res,
                                    D3D12_RESOURCE_STATE_RESOLVE_SOURCE,
                                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                                );
                                if left < right && top < bottom {
                                    self.emit_barrier(
                                        target.resolve_res,
                                        D3D12_RESOURCE_STATE_RESOLVE_DEST,
                                        D3D12_RESOURCE_STATE_COPY_SOURCE,
                                    );
                                    resolve_state = D3D12_RESOURCE_STATE_COPY_SOURCE;
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        self.snapshot_state,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                    );
                                    let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: self.snapshot_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let src_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: target.resolve_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let bx = D3D12_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_tex(
                                        self.cmd_list,
                                        &dst_loc,
                                        left,
                                        top,
                                        0,
                                        &src_loc,
                                        &bx,
                                    );
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                    self.snapshot_state =
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                } else {
                                    resolve_state = D3D12_RESOURCE_STATE_RESOLVE_DEST;
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        self.snapshot_state,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                    self.snapshot_state =
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                }
                            }
                            PassTarget::Root => {
                                let dst_res = if target.effective_scale > 1 {
                                    target.ssaa_res
                                } else {
                                    target.resolve_res
                                };
                                let src_w = target.capacity_width * scale;
                                let src_h = target.capacity_height * scale;
                                let max_w = src_w.min(self.snapshot_w);
                                let max_h = src_h.min(self.snapshot_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                if left < right && top < bottom {
                                    self.emit_barrier(
                                        dst_res,
                                        D3D12_RESOURCE_STATE_RENDER_TARGET,
                                        D3D12_RESOURCE_STATE_COPY_SOURCE,
                                    );
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        self.snapshot_state,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                    );
                                    let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: self.snapshot_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let src_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: dst_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let bx = D3D12_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_tex(
                                        self.cmd_list,
                                        &dst_loc,
                                        left,
                                        top,
                                        0,
                                        &src_loc,
                                        &bx,
                                    );
                                    self.emit_barrier(
                                        dst_res,
                                        D3D12_RESOURCE_STATE_COPY_SOURCE,
                                        D3D12_RESOURCE_STATE_RENDER_TARGET,
                                    );
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                    self.snapshot_state =
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                }
                            }
                            PassTarget::Layer(d) => {
                                if d as usize >= self.layers.len() {
                                    continue;
                                }
                                let max_w = self.layers[d as usize].width.min(self.snapshot_w);
                                let max_h = self.layers[d as usize].height.min(self.snapshot_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                if left < right && top < bottom {
                                    let prev_st = self.layers[d as usize].color_state;
                                    let dst_res = self.layers[d as usize].color_res;
                                    self.emit_barrier(
                                        dst_res,
                                        prev_st,
                                        D3D12_RESOURCE_STATE_COPY_SOURCE,
                                    );
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        self.snapshot_state,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                    );
                                    let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: self.snapshot_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let src_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: dst_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let bx = D3D12_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_tex(
                                        self.cmd_list,
                                        &dst_loc,
                                        left,
                                        top,
                                        0,
                                        &src_loc,
                                        &bx,
                                    );
                                    self.emit_barrier(
                                        dst_res,
                                        D3D12_RESOURCE_STATE_COPY_SOURCE,
                                        D3D12_RESOURCE_STATE_RENDER_TARGET,
                                    );
                                    self.layers[d as usize].color_state =
                                        D3D12_RESOURCE_STATE_RENDER_TARGET;
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                    self.snapshot_state =
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                }
                            }
                            PassTarget::Mask => continue,
                        }

                        let mut mask_slot = self.dummy_srv_slot;
                        if !matches!(mask, MaskSampling::None) {
                            if let Some(m) = &mut self.mask_offscreen {
                                if m.color_state != D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE {
                                    let prev = m.color_state;
                                    let res = m.color_res;
                                    m.color_state = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                    self.emit_barrier(
                                        res,
                                        prev,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                }
                            }
                            if let Some(m) = &self.mask_offscreen {
                                mask_slot = m.srv_slot;
                            }
                        }

                        active_pass = dst;
                        let Some((_, dsv, s)) = bind_pass(self, dst) else {
                            let _ = self.submit_cmd_list(alloc_idx);
                            return false;
                        };
                        active_samples = s;
                        active_dsv = dsv;

                        let Some(pso) = self.pso_for(PsoKey {
                            program: 1,
                            samples: active_samples,
                            has_dsv: active_dsv.is_some(),
                            blend: 0,
                            cull: 0,
                            stencil: 0,
                            color_write: true,
                        }) else {
                            continue;
                        };
                        let uni = CompositeUniforms {
                            color_mode: color_mode as i32,
                            alpha_mode: alpha_mode as i32,
                            use_mask: if matches!(mask, MaskSampling::None) { 0 } else { 1 },
                            invert_mask: if matches!(mask, MaskSampling::Inverted) {
                                1
                            } else {
                                0
                            },
                            mult_opacity: [multiply[0], multiply[1], multiply[2], opacity],
                            screen_pad: [screen[0], screen[1], screen[2], 0.0],
                        };
                        let Some(cbv_va) = self.upload_cbv(&uni) else { continue };
                        let srv_gpu =
                            self.stage_srv_triple(src_srv_slot, snap_srv_slot, mask_slot);
                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        let dr = D3D12_RECT {
                            left: scissor[0] as i32,
                            top: scissor[1] as i32,
                            right: (scissor[0] + scissor[2]) as i32,
                            bottom: (scissor[1] + scissor[3]) as i32,
                        };
                        set_sc(self.cmd_list, 1, &dr);
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        set_root_table(self.cmd_list, 1, srv_gpu);
                        set_root_table(self.cmd_list, 2, linear_samp_gpu);
                        draw_inst(self.cmd_list, 3, 1, 0, 0);
                    }
                    LowOp::DrawLines {
                        seg_offset,
                        seg_count,
                        transform,
                        width_px,
                        color_premul,
                        once_stencil,
                        scissor,
                    } => {
                        if seg_count == 0 {
                            continue;
                        }
                        let seg_bytes = std::slice::from_raw_parts(
                            scratch.floats[seg_offset..].as_ptr() as *const u8,
                            seg_count * 16,
                        );
                        let Some(vb_va) = self.upload_slice(seg_bytes, 16) else { continue };
                        let st_code = if once_stencil && active_dsv.is_some() { 5 } else { 0 };
                        let Some(pso) = self.pso_for(PsoKey {
                            program: 2,
                            samples: active_samples,
                            has_dsv: active_dsv.is_some(),
                            blend: 1,
                            cull: 0,
                            stencil: st_code,
                            color_write: true,
                        }) else {
                            continue;
                        };
                        let uni = LineUniforms {
                            transform,
                            target_size: [draw_w as f32, draw_h as f32],
                            width_px,
                            once_flag: if once_stencil { 1.0 } else { 0.0 },
                            color_premul,
                        };
                        let Some(cbv_va) = self.upload_cbv(&uni) else { continue };
                        let srv_gpu = self.stage_srv_triple(
                            self.dummy_srv_slot,
                            self.dummy_srv_slot,
                            self.dummy_srv_slot,
                        );
                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP);
                        if st_code != 0 {
                            set_st_ref(self.cmd_list, 0);
                        }
                        let dr = D3D12_RECT {
                            left: scissor[0] as i32,
                            top: scissor[1] as i32,
                            right: (scissor[0] + scissor[2]) as i32,
                            bottom: (scissor[1] + scissor[3]) as i32,
                        };
                        set_sc(self.cmd_list, 1, &dr);
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        set_root_table(self.cmd_list, 1, srv_gpu);
                        set_root_table(self.cmd_list, 2, linear_samp_gpu);
                        let vbv = D3D12_VERTEX_BUFFER_VIEW {
                            BufferLocation: vb_va,
                            SizeInBytes: seg_bytes.len() as u32,
                            StrideInBytes: 16,
                        };
                        set_vb(self.cmd_list, 0, 1, &vbv);
                        draw_inst(self.cmd_list, 4, seg_count as u32, 0, 0);
                    }
                    LowOp::DrawPoints {
                        pt_offset,
                        pt_count,
                        transform,
                        radius_px,
                        ring_px,
                        fill_premul,
                        stroke_premul,
                        once_stencil,
                        scissor,
                    } => {
                        if pt_count == 0 {
                            continue;
                        }
                        let pt_bytes = std::slice::from_raw_parts(
                            scratch.floats[pt_offset..].as_ptr() as *const u8,
                            pt_count * 8,
                        );
                        let Some(vb_va) = self.upload_slice(pt_bytes, 16) else { continue };
                        let st_code = if once_stencil && active_dsv.is_some() { 5 } else { 0 };
                        let Some(pso) = self.pso_for(PsoKey {
                            program: 3,
                            samples: active_samples,
                            has_dsv: active_dsv.is_some(),
                            blend: 1,
                            cull: 0,
                            stencil: st_code,
                            color_write: true,
                        }) else {
                            continue;
                        };
                        let uni = PointUniforms {
                            transform,
                            target_size: [draw_w as f32, draw_h as f32],
                            radius_px,
                            ring_px,
                            fill_premul,
                            stroke_premul,
                            once_flag: if once_stencil { 1.0 } else { 0.0 },
                            _pad: [0.0; 3],
                        };
                        let Some(cbv_va) = self.upload_cbv(&uni) else { continue };
                        let srv_gpu = self.stage_srv_triple(
                            self.dummy_srv_slot,
                            self.dummy_srv_slot,
                            self.dummy_srv_slot,
                        );
                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP);
                        if st_code != 0 {
                            set_st_ref(self.cmd_list, 0);
                        }
                        let dr = D3D12_RECT {
                            left: scissor[0] as i32,
                            top: scissor[1] as i32,
                            right: (scissor[0] + scissor[2]) as i32,
                            bottom: (scissor[1] + scissor[3]) as i32,
                        };
                        set_sc(self.cmd_list, 1, &dr);
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        set_root_table(self.cmd_list, 1, srv_gpu);
                        set_root_table(self.cmd_list, 2, linear_samp_gpu);
                        let vbv = D3D12_VERTEX_BUFFER_VIEW {
                            BufferLocation: vb_va,
                            SizeInBytes: pt_bytes.len() as u32,
                            StrideInBytes: 8,
                        };
                        set_vb(self.cmd_list, 0, 1, &vbv);
                        draw_inst(self.cmd_list, 4, pt_count as u32, 0, 0);
                    }
                }
            }

            let _ = active_pass;

            // Final MSAA or 2x SSAA resolve into `target.resolve_res`, restoring `target.external_state`.
            if target.effective_samples > 1 && !target.msaa_res.is_null() {
                self.emit_barrier(
                    target.msaa_res,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                    D3D12_RESOURCE_STATE_RESOLVE_SOURCE,
                );
                self.emit_barrier(
                    target.resolve_res,
                    resolve_state,
                    D3D12_RESOURCE_STATE_RESOLVE_DEST,
                );
                resolve_sub(
                    self.cmd_list,
                    target.resolve_res,
                    0,
                    target.msaa_res,
                    0,
                    DXGI_FORMAT_R8G8B8A8_UNORM,
                );
                self.emit_barrier(
                    target.msaa_res,
                    D3D12_RESOURCE_STATE_RESOLVE_SOURCE,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                );
                self.emit_barrier(
                    target.resolve_res,
                    D3D12_RESOURCE_STATE_RESOLVE_DEST,
                    ext_state,
                );
            } else if scale == 2
                && !target.ssaa_res.is_null()
                && target.resolve_rtv_slot.is_some()
                && target.ssaa_srv_slot.is_some()
            {
                self.emit_barrier(
                    target.ssaa_res,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                    D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                );
                self.emit_barrier(
                    target.resolve_res,
                    resolve_state,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                );
                let rtv = self.rtv_handle(target.resolve_rtv_slot.unwrap());
                om_set_rt(self.cmd_list, 1, &rtv, 0, ptr::null());
                clear_rtv(self.cmd_list, rtv, &zero_rgba, 0, ptr::null());
                let out_w = width.max(1);
                let out_h = height.max(1);
                let ds_vp = D3D12_VIEWPORT {
                    TopLeftX: 0.0,
                    TopLeftY: 0.0,
                    Width: out_w as f32,
                    Height: out_h as f32,
                    MinDepth: 0.0,
                    MaxDepth: 1.0,
                };
                let ds_sc = D3D12_RECT {
                    left: 0,
                    top: 0,
                    right: out_w as i32,
                    bottom: out_h as i32,
                };
                set_vp(self.cmd_list, 1, &ds_vp);
                set_sc(self.cmd_list, 1, &ds_sc);
                if let Some(pso) = self.pso_for(PsoKey {
                    program: 4,
                    samples: 1,
                    has_dsv: false,
                    blend: 0,
                    cull: 0,
                    stencil: 0,
                    color_write: true,
                }) {
                    let uni = DownsampleUniforms {
                        inv_src_size: [
                            1.0 / (target.capacity_width * 2) as f32,
                            1.0 / (target.capacity_height * 2) as f32,
                        ],
                        _pad: [0.0; 2],
                    };
                    if let Some(cbv_va) = self.upload_cbv(&uni) {
                        let srv_gpu = self.stage_srv_triple(
                            target.ssaa_srv_slot.unwrap(),
                            self.dummy_srv_slot,
                            self.dummy_srv_slot,
                        );
                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        set_root_table(self.cmd_list, 1, srv_gpu);
                        set_root_table(self.cmd_list, 2, linear_samp_gpu);
                        draw_inst(self.cmd_list, 3, 1, 0, 0);
                    }
                }
                self.emit_barrier(
                    target.ssaa_res,
                    D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                );
                self.emit_barrier(
                    target.resolve_res,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                    ext_state,
                );
            } else {
                self.emit_barrier(
                    target.resolve_res,
                    resolve_state,
                    ext_state,
                );
            }

            let fv = self.submit_cmd_list(alloc_idx);
            self.frame_fences.push_back(fv);
            !self.is_device_removed()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::gpu::{
        software::SoftwareBackend, GpuEngine, CMD_BEGIN_GROUP, CMD_DRAW_LEAF, CMD_END_GROUP,
        CMD_LINE_BATCH, PIXEL_RGBA8_STRAIGHT,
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
                cmds.push(CMD_LINE_BATCH);
                cmds.push(0xFFFF_FFFF);
                cmds.push(2.0f32.to_bits());
                cmds.push(1);
                for f in [4.0f32, 60.0, 60.0, 60.0] {
                    cmds.push(f.to_bits());
                }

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
                    sw_cmds.push(CMD_LINE_BATCH);
                    sw_cmds.push(0xFFFF_FFFF);
                    sw_cmds.push(2.0f32.to_bits());
                    sw_cmds.push(1);
                    for f in [4.0f32, 60.0, 60.0, 60.0] {
                        sw_cmds.push(f.to_bits());
                    }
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

    #[test]
    fn d3d12_skiko_swapchain_tearing_upgrade_unlocks_uncapped_present_and_survives_resize() {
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
            fn DestroyWindow(hWnd: *mut c_void) -> BOOL;
        }

        unsafe {
            let Some((device, queue)) = create_hw_device_and_queue() else {
                return;
            };
            let hwnd = CreateWindowExA(
                0,
                c"STATIC".as_ptr(),
                c"p2l_d3d12_tearing_test".as_ptr(),
                0x8000_0000, // WS_POPUP (hidden)
                0,
                0,
                320,
                240,
                ptr::null_mut(),
                ptr::null_mut(),
                ptr::null_mut(),
                ptr::null_mut(),
            );
            if hwnd.is_null() {
                com_release(queue);
                com_release(device);
                return;
            }

            let mut factory5: *mut c_void = ptr::null_mut();
            if CreateDXGIFactory1(&IID_IDXGIFACTORY5, &mut factory5) < 0 || factory5.is_null() {
                DestroyWindow(hwnd);
                com_release(queue);
                com_release(device);
                return;
            }

            let check_feat: unsafe extern "system" fn(*mut c_void, u32, *mut c_void, u32) -> HRESULT =
                std::mem::transmute(vtable_slot(factory5, 28));
            let mut allow_tearing: BOOL = 0;
            let feat_ok = check_feat(
                factory5,
                DXGI_FEATURE_PRESENT_ALLOW_TEARING,
                &mut allow_tearing as *mut BOOL as *mut c_void,
                4,
            ) >= 0
                && allow_tearing != 0;

            // Create a Skiko-identical FLIP_DISCARD swapchain WITHOUT ALLOW_TEARING (Flags = 0, Scaling = STRETCH = 0).
            let create_sc_hwnd: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *mut c_void,
                *const DXGI_SWAP_CHAIN_DESC1,
                *const c_void,
                *mut c_void,
                *mut *mut c_void,
            ) -> HRESULT = std::mem::transmute(vtable_slot(factory5, 15));
            let sc_desc = DXGI_SWAP_CHAIN_DESC1 {
                Width: 320,
                Height: 240,
                Format: DXGI_FORMAT_R8G8B8A8_UNORM,
                Stereo: 0,
                SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                BufferUsage: 0x20, // DXGI_USAGE_RENDER_TARGET_OUTPUT
                BufferCount: 2,
                Scaling: 0,    // DXGI_SCALING_STRETCH
                SwapEffect: 4, // DXGI_SWAP_EFFECT_FLIP_DISCARD
                AlphaMode: 0,  // DXGI_ALPHA_MODE_UNSPECIFIED
                Flags: 0,
            };
            let mut sc1: *mut c_void = ptr::null_mut();
            let hr = create_sc_hwnd(factory5, queue, hwnd, &sc_desc, ptr::null(), ptr::null_mut(), &mut sc1);
            com_release(factory5);
            if hr < 0 || sc1.is_null() {
                DestroyWindow(hwnd);
                com_release(queue);
                com_release(device);
                return;
            }
            let qi: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
                std::mem::transmute(vtable_slot(sc1, 0));
            let mut sc3: *mut c_void = ptr::null_mut();
            assert!(qi(sc1, &IID_IDXGISWAPCHAIN3, &mut sc3) >= 0 && !sc3.is_null());
            com_release(sc1);

            let get_buf: unsafe extern "system" fn(*mut c_void, u32, *const GUID, *mut *mut c_void) -> HRESULT =
                std::mem::transmute(vtable_slot(sc3, 9));
            let mut b0: *mut c_void = ptr::null_mut();
            let mut b1: *mut c_void = ptr::null_mut();
            assert!(get_buf(sc3, 0, &IID_ID3D12_RESOURCE, &mut b0) >= 0 && !b0.is_null());
            assert!(get_buf(sc3, 1, &IID_ID3D12_RESOURCE, &mut b1) >= 0 && !b1.is_null());

            // Build mock Skiko `DirectXDevice` word layout.
            let mut fake_dx_device = [0u64; 14];
            fake_dx_device[0] = hwnd as u64;
            fake_dx_device[2] = device as u64;
            fake_dx_device[3] = queue as u64;
            fake_dx_device[6] = device as u64;
            fake_dx_device[7] = sc3 as u64;
            fake_dx_device[8] = queue as u64;
            fake_dx_device[9] = b0 as u64;
            fake_dx_device[10] = b1 as u64;

            let upgraded = enable_skiko_d3d12_tearing(
                fake_dx_device.as_mut_ptr() as u64,
                hwnd as u64,
            );
            if feat_ok {
                assert!(upgraded, "Tearing upgrade should succeed when DXGI supports tearing");
                let wrapped_sc = fake_dx_device[7] as *mut c_void;
                assert!(!wrapped_sc.is_null());
                assert_ne!(fake_dx_device[9], 0);
                assert_ne!(fake_dx_device[10], 0);

                // Verify GetDesc1 reports ALLOW_TEARING.
                let get_desc1: unsafe extern "system" fn(*mut c_void, *mut DXGI_SWAP_CHAIN_DESC1) -> HRESULT =
                    std::mem::transmute(vtable_slot(wrapped_sc, 18));
                let mut after_desc: DXGI_SWAP_CHAIN_DESC1 = std::mem::zeroed();
                assert!(get_desc1(wrapped_sc, &mut after_desc) >= 0);
                assert_ne!(after_desc.Flags & DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING, 0);

                // Verify Skiko-style Present(0, 0) runs uncapped without VBlank stall.
                let present: unsafe extern "system" fn(*mut c_void, u32, u32) -> HRESULT =
                    std::mem::transmute(vtable_slot(wrapped_sc, 8));
                for _ in 0..32 {
                    assert!(present(wrapped_sc, 0, 0) >= 0);
                }
                let _ = wait_d3d12_queue_idle(device, queue);

                // Verify Skiko-style ResizeBuffers(..., Flags = 0) on odd HiDPI dimensions preserves ALLOW_TEARING!
                com_release(fake_dx_device[9] as *mut c_void);
                com_release(fake_dx_device[10] as *mut c_void);
                fake_dx_device[9] = 0;
                fake_dx_device[10] = 0;
                let resize: unsafe extern "system" fn(*mut c_void, u32, u32, u32, u32, u32) -> HRESULT =
                    std::mem::transmute(vtable_slot(wrapped_sc, 13));
                assert!(
                    resize(wrapped_sc, 2, 333, 221, DXGI_FORMAT_R8G8B8A8_UNORM, 0) >= 0,
                    "ResizeBuffers with Flags=0 must succeed via TearingSwapChain3 proxy"
                );
                let mut resized_desc: DXGI_SWAP_CHAIN_DESC1 = std::mem::zeroed();
                assert!(get_desc1(wrapped_sc, &mut resized_desc) >= 0);
                assert_eq!(resized_desc.Width, 333);
                assert_eq!(resized_desc.Height, 221);
                assert_ne!(resized_desc.Flags & DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING, 0);
            }

            if fake_dx_device[9] != 0 {
                com_release(fake_dx_device[9] as *mut c_void);
            }
            if fake_dx_device[10] != 0 {
                com_release(fake_dx_device[10] as *mut c_void);
            }
            if fake_dx_device[7] != 0 {
                com_release(fake_dx_device[7] as *mut c_void);
            }
            DestroyWindow(hwnd);
            com_release(queue);
            com_release(device);
        }
    }
}
