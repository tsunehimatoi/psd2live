//! Windows Direct3D 12 Skiko window interop (probe + `TearingSwapChain3` COM proxy)
//! and standalone zero-copy GPU editor overlay renderer.

#![allow(non_snake_case, non_camel_case_types, clippy::too_many_arguments)]

use crate::overlay::{lower_overlay_commands, OverlayOp, OverlayScratch};
use std::collections::{HashMap, VecDeque};
#[cfg(not(p2l_precompiled_d3d12_shaders))]
use std::ffi::CStr;
use std::ffi::{c_char, c_void};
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
const IID_IDXGIFACTORY5: GUID = GUID {
    data1: 0x7632_e1f5,
    data2: 0xee65,
    data3: 0x4dca,
    data4: [0x87, 0xfd, 0x84, 0xcd, 0x75, 0xf8, 0x83, 0x8d],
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

#[cfg(not(p2l_precompiled_d3d12_shaders))]
const LOAD_LIBRARY_SEARCH_SYSTEM32: u32 = 0x0000_0800;

#[link(name = "kernel32", kind = "dylib")]
extern "system" {
    fn VirtualQuery(
        lpAddress: *const c_void,
        lpBuffer: *mut MEMORY_BASIC_INFORMATION,
        dwLength: usize,
    ) -> usize;
    #[cfg(not(p2l_precompiled_d3d12_shaders))]
    fn LoadLibraryExA(lpLibFileName: *const c_char, hFile: *mut c_void, dwFlags: u32) -> *mut c_void;
    #[cfg(not(p2l_precompiled_d3d12_shaders))]
    fn GetProcAddress(hModule: *mut c_void, lpProcName: *const c_char) -> *mut c_void;
    #[cfg(not(p2l_precompiled_d3d12_shaders))]
    fn FreeLibrary(hLibModule: *mut c_void) -> BOOL;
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
            return false;
        }
        if (mbi.Protect & 0x101) != 0
            || (mbi.Protect & (0x02 | 0x04 | 0x08 | 0x20 | 0x40 | 0x80)) == 0
        {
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

// ---------------------------------------------------------------------------
// 1. Skiko Direct3D 12 Probe & TearingSwapChain3 COM Proxy
// ---------------------------------------------------------------------------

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
struct DXGI_SAMPLE_DESC {
    Count: u32,
    Quality: u32,
}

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

unsafe extern "system" fn tsc_qi(
    this: *mut c_void,
    riid: *const GUID,
    ppv: *mut *mut c_void,
) -> HRESULT {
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
    me.ref_count
        .fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        + 1
}

unsafe extern "system" fn tsc_release(this: *mut c_void) -> u32 {
    let me = &*(this as *const TearingSwapChain3);
    let prev = me
        .ref_count
        .fetch_sub(1, std::sync::atomic::Ordering::Release);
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

unsafe extern "system" fn tsc_set_priv(
    this: *mut c_void,
    a: *const GUID,
    b: u32,
    c: *const c_void,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, u32, *const c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 3));
    f(inner, a, b, c)
}
unsafe extern "system" fn tsc_set_priv_if(
    this: *mut c_void,
    a: *const GUID,
    b: *const c_void,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, *const c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 4));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_get_priv(
    this: *mut c_void,
    a: *const GUID,
    b: *mut u32,
    c: *mut c_void,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, *mut u32, *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 5));
    f(inner, a, b, c)
}
unsafe extern "system" fn tsc_get_parent(
    this: *mut c_void,
    a: *const GUID,
    b: *mut *mut c_void,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 6));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_get_device(
    this: *mut c_void,
    a: *const GUID,
    b: *mut *mut c_void,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 7));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_present(
    this: *mut c_void,
    sync_interval: u32,
    flags: u32,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, u32) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 8));
    if sync_interval == 0 && (flags & DXGI_PRESENT_ALLOW_TEARING) == 0 {
        let hr = f(inner, 0, flags | DXGI_PRESENT_ALLOW_TEARING);
        if hr >= 0 {
            return hr;
        }
    }
    f(inner, sync_interval, flags)
}
unsafe extern "system" fn tsc_get_buffer(
    this: *mut c_void,
    a: u32,
    b: *const GUID,
    c: *mut *mut c_void,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, *const GUID, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 9));
    f(inner, a, b, c)
}
unsafe extern "system" fn tsc_set_fs(
    this: *mut c_void,
    a: BOOL,
    b: *mut c_void,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, BOOL, *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 10));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_get_fs(
    this: *mut c_void,
    a: *mut BOOL,
    b: *mut *mut c_void,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut BOOL, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 11));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_get_desc(this: *mut c_void, a: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 12));
    f(inner, a)
}
unsafe extern "system" fn tsc_resize_buffers(
    this: *mut c_void,
    count: u32,
    w: u32,
    h: u32,
    fmt: u32,
    flags: u32,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, u32, u32, u32, u32) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 13));
    let hr = f(inner, count, w, h, fmt, flags | DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING);
    if hr >= 0 {
        hr
    } else {
        f(inner, count, w, h, fmt, flags)
    }
}
unsafe extern "system" fn tsc_resize_target(this: *mut c_void, a: *const c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 14));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_output(this: *mut c_void, a: *mut *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 15));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_stats(this: *mut c_void, a: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 16));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_present_cnt(this: *mut c_void, a: *mut u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut u32) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 17));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_desc1(
    this: *mut c_void,
    a: *mut DXGI_SWAP_CHAIN_DESC1,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut DXGI_SWAP_CHAIN_DESC1) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 18));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_fs_desc(this: *mut c_void, a: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 19));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_hwnd(this: *mut c_void, a: *mut *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 20));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_core_win(
    this: *mut c_void,
    a: *const GUID,
    b: *mut *mut c_void,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 21));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_present1(
    this: *mut c_void,
    sync_interval: u32,
    flags: u32,
    params: *const c_void,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, u32, *const c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 22));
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
    let f: unsafe extern "system" fn(*mut c_void) -> BOOL =
        std::mem::transmute(vtable_slot(inner, 23));
    f(inner)
}
unsafe extern "system" fn tsc_get_restrict(this: *mut c_void, a: *mut *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 24));
    f(inner, a)
}
unsafe extern "system" fn tsc_set_bg(this: *mut c_void, a: *const c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 25));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_bg(this: *mut c_void, a: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 26));
    f(inner, a)
}
unsafe extern "system" fn tsc_set_rot(this: *mut c_void, a: u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 27));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_rot(this: *mut c_void, a: *mut u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut u32) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 28));
    f(inner, a)
}
unsafe extern "system" fn tsc_set_src_size(this: *mut c_void, a: u32, b: u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, u32) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 29));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_get_src_size(
    this: *mut c_void,
    a: *mut u32,
    b: *mut u32,
) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut u32, *mut u32) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 30));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_set_max_lat(this: *mut c_void, a: u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 31));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_max_lat(this: *mut c_void, a: *mut u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut u32) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 32));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_wait_obj(this: *mut c_void) -> *mut c_void {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void) -> *mut c_void =
        std::mem::transmute(vtable_slot(inner, 33));
    f(inner)
}
unsafe extern "system" fn tsc_set_mat(this: *mut c_void, a: *const c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *const c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 34));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_mat(this: *mut c_void, a: *mut c_void) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 35));
    f(inner, a)
}
unsafe extern "system" fn tsc_get_back_idx(this: *mut c_void) -> u32 {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void) -> u32 =
        std::mem::transmute(vtable_slot(inner, 36));
    f(inner)
}
unsafe extern "system" fn tsc_check_cs(this: *mut c_void, a: u32, b: *mut u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32, *mut u32) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 37));
    f(inner, a, b)
}
unsafe extern "system" fn tsc_set_cs1(this: *mut c_void, a: u32) -> HRESULT {
    let inner = (*(this as *const TearingSwapChain3)).inner;
    let f: unsafe extern "system" fn(*mut c_void, u32) -> HRESULT =
        std::mem::transmute(vtable_slot(inner, 38));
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
    let f: unsafe extern "system" fn(
        *mut c_void,
        u32,
        u32,
        u32,
        u32,
        u32,
        *const u32,
        *const *mut c_void,
    ) -> HRESULT = std::mem::transmute(vtable_slot(inner, 39));
    let hr = f(
        inner,
        count,
        w,
        h,
        fmt,
        flags | DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING,
        mask,
        queues,
    );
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
    let create_fence: unsafe extern "system" fn(
        *mut c_void,
        u64,
        u32,
        *const GUID,
        *mut *mut c_void,
    ) -> HRESULT = std::mem::transmute(vtable_slot(device, 36));
    let mut fence: *mut c_void = ptr::null_mut();
    if create_fence(device, 0, 0, &IID_ID3D12_FENCE, &mut fence) < 0 || fence.is_null() {
        return false;
    }
    let q_signal: unsafe extern "system" fn(*mut c_void, *mut c_void, u64) -> HRESULT =
        std::mem::transmute(vtable_slot(queue, 14));
    if q_signal(queue, fence, 1) < 0 {
        com_release(fence);
        return false;
    }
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
/// `DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING` (`Present(0, DXGI_PRESENT_ALLOW_TEARING)` + `DXGI_SCALING_NONE`).
pub fn enable_skiko_d3d12_tearing(directx_device_ptr: u64, expected_hwnd: u64) -> bool {
    let mut dev_u64 = 0u64;
    let mut queue_u64 = 0u64;
    if !probe_skiko_d3d12(
        directx_device_ptr,
        expected_hwnd,
        &mut dev_u64,
        &mut queue_u64,
    ) {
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
        if desc1.SwapEffect != 3 && desc1.SwapEffect != 4 {
            return false;
        }

        let get_parent: unsafe extern "system" fn(
            *mut c_void,
            *const GUID,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(old_sc, 6));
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

        let get_buf: unsafe extern "system" fn(
            *mut c_void,
            u32,
            *const GUID,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(old_sc, 9));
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
        if create_sc_hwnd(
            factory5,
            queue,
            sc_hwnd,
            &try_desc,
            ptr::null(),
            ptr::null_mut(),
            &mut new_sc1,
        ) >= 0
            && !new_sc1.is_null()
        {
            tearing_enabled = true;
        } else {
            new_sc1 = ptr::null_mut();
            try_desc.Scaling = desc1.Scaling;
            if create_sc_hwnd(
                factory5,
                queue,
                sc_hwnd,
                &try_desc,
                ptr::null(),
                ptr::null_mut(),
                &mut new_sc1,
            ) >= 0
                && !new_sc1.is_null()
            {
                tearing_enabled = true;
            } else {
                new_sc1 = ptr::null_mut();
                let _ = create_sc_hwnd(
                    factory5,
                    queue,
                    sc_hwnd,
                    &desc1,
                    ptr::null(),
                    ptr::null_mut(),
                    &mut new_sc1,
                );
            }
        }

        if new_sc1.is_null() {
            com_release(factory5);
            return false;
        }

        if tearing_enabled {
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

        let new_get_buf: unsafe extern "system" fn(
            *mut c_void,
            u32,
            *const GUID,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(real_sc3, 9));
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

// ---------------------------------------------------------------------------
// 2. Native Direct3D 12 Zero-Copy Overlay Renderer
// ---------------------------------------------------------------------------

const DXGI_FORMAT_UNKNOWN: u32 = 0;
const DXGI_FORMAT_R32G32B32A32_FLOAT: u32 = 2;
const DXGI_FORMAT_R32G32_FLOAT: u32 = 16;
const DXGI_FORMAT_R8G8B8A8_UNORM: u32 = 28;
const DXGI_FORMAT_R32_UINT: u32 = 42;
const DXGI_FORMAT_D24_UNORM_S8_UINT: u32 = 45;

const D3D12_COMMAND_LIST_TYPE_DIRECT: u32 = 0;
const D3D12_DESCRIPTOR_HEAP_TYPE_RTV: u32 = 2;
const D3D12_DESCRIPTOR_HEAP_TYPE_DSV: u32 = 3;
const D3D12_DESCRIPTOR_HEAP_FLAG_NONE: u32 = 0;

const D3D12_HEAP_TYPE_DEFAULT: u32 = 1;
const D3D12_HEAP_TYPE_UPLOAD: u32 = 2;
#[cfg(test)]
const D3D12_HEAP_TYPE_READBACK: u32 = 3;

const D3D12_RESOURCE_DIMENSION_BUFFER: u32 = 1;
const D3D12_RESOURCE_DIMENSION_TEXTURE2D: u32 = 3;

const D3D12_TEXTURE_LAYOUT_UNKNOWN: u32 = 0;
const D3D12_TEXTURE_LAYOUT_ROW_MAJOR: u32 = 1;

const D3D12_RESOURCE_FLAG_NONE: u32 = 0;
#[cfg(test)]
const D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET: u32 = 0x1;
const D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL: u32 = 0x2;

const D3D12_RESOURCE_STATE_COMMON: u32 = 0;
const D3D12_RESOURCE_STATE_GENERIC_READ: u32 = 0x1 | 0x2 | 0x40 | 0x80 | 0x200 | 0x800;
const D3D12_RESOURCE_STATE_RENDER_TARGET: u32 = 0x4;
const D3D12_RESOURCE_STATE_DEPTH_WRITE: u32 = 0x10;
#[cfg(test)]
const D3D12_RESOURCE_STATE_COPY_DEST: u32 = 0x400;
#[cfg(test)]
const D3D12_RESOURCE_STATE_COPY_SOURCE: u32 = 0x800;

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
struct D3D12_DEPTH_STENCIL_VALUE {
    Depth: f32,
    Stencil: u8,
}

#[repr(C)]
#[derive(Clone, Copy)]
union D3D12_CLEAR_VALUE_UNION {
    Color: [f32; 4],
    DepthStencil: D3D12_DEPTH_STENCIL_VALUE,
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
    Type: u32,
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
struct D3D12_ROOT_DESCRIPTOR {
    ShaderRegister: u32,
    RegisterSpace: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D12_ROOT_DESCRIPTOR_TABLE {
    NumDescriptorRanges: u32,
    pDescriptorRanges: *const c_void,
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
    ParameterType: u32,
    u: D3D12_ROOT_PARAMETER_UNION,
    ShaderVisibility: u32,
}

#[repr(C)]
struct D3D12_ROOT_SIGNATURE_DESC {
    NumParameters: u32,
    pParameters: *const D3D12_ROOT_PARAMETER,
    NumStaticSamplers: u32,
    pStaticSamplers: *const c_void,
    Flags: u32,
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

const _: () = {
    assert!(std::mem::size_of::<D3D12_RESOURCE_DESC>() == 56);
    assert!(std::mem::size_of::<D3D12_CLEAR_VALUE>() == 20);
    assert!(std::mem::size_of::<D3D12_RESOURCE_BARRIER>() == 32);
    assert!(std::mem::size_of::<D3D12_ROOT_PARAMETER>() == 32);
    assert!(std::mem::size_of::<D3D12_GRAPHICS_PIPELINE_STATE_DESC>() == 656);
};

#[repr(C)]
#[derive(Clone, Copy)]
struct SolidUniforms {
    transform: [f32; 4],
    target_size: [f32; 2],
    _pad0: [f32; 2],
    solid_rgba: [f32; 4],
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

#[cfg(not(p2l_precompiled_d3d12_shaders))]
const HLSL_SOURCE: &str = include_str!("overlay_d3d12.hlsl");

unsafe fn heap_cpu_start(heap: *mut c_void) -> D3D12_CPU_DESCRIPTOR_HANDLE {
    let mut out = D3D12_CPU_DESCRIPTOR_HANDLE { ptr: 0 };
    let f: unsafe extern "system" fn(
        *mut c_void,
        *mut D3D12_CPU_DESCRIPTOR_HANDLE,
    ) -> *mut D3D12_CPU_DESCRIPTOR_HANDLE = std::mem::transmute(vtable_slot(heap, 9));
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

struct UploadPage {
    resource: *mut c_void,
    cpu_ptr: *mut u8,
    gpu_va: u64,
    cap: usize,
    used: usize,
    fence_val: u64,
}

struct CachedDsv {
    ds_res: *mut c_void,
    dsv_slot: u32,
    last_used: u64,
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct PsoKey {
    program: u8,     // 0=solid, 1=line, 2=point
    rtv_format: u32, // DXGI_FORMAT
    stencil: u8,     // 0=disabled, 1=invert_eo, 2=cover_eo, 3=once
    color_write: bool,
}

const RTV_RING_SLOTS: u32 = 16;
const MAX_DSVS: u32 = 64;
const MAX_CACHED_STENCILS: usize = 8;
const MAX_FRAMES_IN_FLIGHT: usize = 3;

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
    vs_solid: Vec<u8>,
    ps_solid: Vec<u8>,
    vs_line: Vec<u8>,
    ps_line: Vec<u8>,
    vs_point: Vec<u8>,
    ps_point: Vec<u8>,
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

            #[cfg(p2l_precompiled_d3d12_shaders)]
            let (vs_solid, ps_solid, vs_line, ps_line, vs_point, ps_point) = (
                include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_solid_vs.dxbc")).to_vec(),
                include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_solid_fs.dxbc")).to_vec(),
                include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_line_vs.dxbc")).to_vec(),
                include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_line_fs.dxbc")).to_vec(),
                include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_point_vs.dxbc")).to_vec(),
                include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_point_fs.dxbc")).to_vec(),
            );

            #[cfg(not(p2l_precompiled_d3d12_shaders))]
            let (vs_solid, ps_solid, vs_line, ps_line, vs_point, ps_point) = {
                struct LibGuard(*mut c_void);
                impl Drop for LibGuard {
                    fn drop(&mut self) {
                        if !self.0.is_null() {
                            unsafe { FreeLibrary(self.0) };
                        }
                    }
                }
                let d3dc = LoadLibraryExA(
                    c"d3dcompiler_47.dll".as_ptr(),
                    ptr::null_mut(),
                    LOAD_LIBRARY_SEARCH_SYSTEM32,
                );
                if d3dc.is_null() {
                    return Err("d3dcompiler_47.dll unavailable on this Windows system".to_string());
                }
                let _d3dc_guard = LibGuard(d3dc);
                let compile_ptr = GetProcAddress(d3dc, c"D3DCompile".as_ptr());
                if compile_ptr.is_null() {
                    return Err("D3DCompile entry point missing in d3dcompiler_47.dll".to_string());
                }
                type D3DCompileFn = unsafe extern "system" fn(
                    *const c_void,
                    usize,
                    *const c_char,
                    *const c_void,
                    *const c_void,
                    *const c_char,
                    *const c_char,
                    u32,
                    u32,
                    *mut *mut c_void,
                    *mut *mut c_void,
                ) -> HRESULT;
                let d3d_compile: D3DCompileFn = std::mem::transmute(compile_ptr);
                let compile_hlsl = |entry: &CStr, profile: &CStr| -> Result<Vec<u8>, String> {
                    let mut code_blob: *mut c_void = ptr::null_mut();
                    let mut err_blob: *mut c_void = ptr::null_mut();
                    let hr = d3d_compile(
                        HLSL_SOURCE.as_ptr() as *const c_void,
                        HLSL_SOURCE.len(),
                        c"overlay_d3d12.hlsl".as_ptr(),
                        ptr::null(),
                        ptr::null(),
                        entry.as_ptr(),
                        profile.as_ptr(),
                        1 << 15,
                        0,
                        &mut code_blob,
                        &mut err_blob,
                    );
                    if !err_blob.is_null() {
                        com_release(err_blob);
                    }
                    if hr < 0 || code_blob.is_null() {
                        if !code_blob.is_null() {
                            com_release(code_blob);
                        }
                        return Err(format!("HLSL compile failed ({entry:?}): 0x{:08x}", hr as u32));
                    }
                    let (p, n) = blob_bytes(code_blob);
                    let vec = if !p.is_null() && n > 0 {
                        std::slice::from_raw_parts(p as *const u8, n).to_vec()
                    } else {
                        Vec::new()
                    };
                    com_release(code_blob);
                    if vec.is_empty() {
                        return Err(format!("HLSL compile returned empty bytecode ({entry:?})"));
                    }
                    Ok(vec)
                };
                (
                    compile_hlsl(c"p2l_ov_solid_vs", c"vs_5_0")?,
                    compile_hlsl(c"p2l_ov_solid_fs", c"ps_5_0")?,
                    compile_hlsl(c"p2l_ov_line_vs", c"vs_5_0")?,
                    compile_hlsl(c"p2l_ov_line_fs", c"ps_5_0")?,
                    compile_hlsl(c"p2l_ov_point_vs", c"vs_5_0")?,
                    compile_hlsl(c"p2l_ov_point_fs", c"ps_5_0")?,
                )
            };

            // Minimal root signature: [0] Root CBV(b0), ALL visibility.
            let params = [D3D12_ROOT_PARAMETER {
                ParameterType: 2, // CBV
                u: D3D12_ROOT_PARAMETER_UNION {
                    Descriptor: D3D12_ROOT_DESCRIPTOR {
                        ShaderRegister: 0,
                        RegisterSpace: 0,
                    },
                },
                ShaderVisibility: 0, // ALL
            }];
            let rs_desc = D3D12_ROOT_SIGNATURE_DESC {
                NumParameters: 1,
                pParameters: params.as_ptr(),
                NumStaticSamplers: 0,
                pStaticSamplers: ptr::null(),
                Flags: 0x1, // ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT
            };
            let mut rs_blob: *mut c_void = ptr::null_mut();
            let mut rs_err: *mut c_void = ptr::null_mut();
            let hr = D3D12SerializeRootSignature(&rs_desc, 1, &mut rs_blob, &mut rs_err);
            if !rs_err.is_null() {
                com_release(rs_err);
            }
            if hr < 0 || rs_blob.is_null() {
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
                return Err(format!("CreateRootSignature failed: 0x{:08x}", hr as u32));
            }
            cleanup.track(root_sig);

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

            let mut make_heap = |ty: u32, num: u32| -> Result<*mut c_void, String> {
                let create_heap: unsafe extern "system" fn(
                    *mut c_void,
                    *const D3D12_DESCRIPTOR_HEAP_DESC,
                    *const GUID,
                    *mut *mut c_void,
                ) -> HRESULT = std::mem::transmute(vtable_slot(device, 14));
                let desc = D3D12_DESCRIPTOR_HEAP_DESC {
                    Type: ty,
                    NumDescriptors: num,
                    Flags: D3D12_DESCRIPTOR_HEAP_FLAG_NONE,
                    NodeMask: 0,
                };
                let mut h: *mut c_void = ptr::null_mut();
                let hr = create_heap(device, &desc, &IID_ID3D12_DESCRIPTOR_HEAP, &mut h);
                if hr < 0 || h.is_null() {
                    Err(format!("CreateDescriptorHeap({ty}) failed: 0x{:08x}", hr as u32))
                } else {
                    Ok(cleanup.track(h))
                }
            };
            let rtv_heap = make_heap(D3D12_DESCRIPTOR_HEAP_TYPE_RTV, RTV_RING_SLOTS)?;
            let dsv_heap = make_heap(D3D12_DESCRIPTOR_HEAP_TYPE_DSV, MAX_DSVS)?;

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
                vs_solid,
                ps_solid,
                vs_line,
                ps_line,
                vs_point,
                ps_point,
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
        let init_state = D3D12_RESOURCE_STATE_GENERIC_READ;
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
        let (vs, ps) = match key.program {
            0 => (&self.vs_solid, &self.ps_solid),
            1 => (&self.vs_line, &self.ps_line),
            _ => (&self.vs_point, &self.ps_point),
        };
        let solid_inputs = [D3D12_INPUT_ELEMENT_DESC {
            SemanticName: c"POSITION".as_ptr(),
            SemanticIndex: 0,
            Format: DXGI_FORMAT_R32G32_FLOAT,
            InputSlot: 0,
            AlignedByteOffset: 0,
            InputSlotClass: 0,
            InstanceDataStepRate: 0,
        }];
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
                pInputElementDescs: solid_inputs.as_ptr(),
                NumElements: 1,
            },
            1 => D3D12_INPUT_LAYOUT_DESC {
                pInputElementDescs: line_inputs.as_ptr(),
                NumElements: 1,
            },
            _ => D3D12_INPUT_LAYOUT_DESC {
                pInputElementDescs: point_inputs.as_ptr(),
                NumElements: 1,
            },
        };

        let rt_blend = D3D12_RENDER_TARGET_BLEND_DESC {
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

        // D3D12_STENCIL_OP: KEEP=1, ZERO=2, INCR_SAT=4, INVERT=6
        // D3D12_COMPARISON_FUNC: EQUAL=3, NOT_EQUAL=6, ALWAYS=8
        let (st_enable, st_op) = match key.stencil {
            0 => (
                0,
                D3D12_DEPTH_STENCILOP_DESC {
                    StencilFailOp: 1,
                    StencilDepthFailOp: 1,
                    StencilPassOp: 1,
                    StencilFunc: 8,
                },
            ),
            1 => (
                1,
                D3D12_DEPTH_STENCILOP_DESC {
                    StencilFailOp: 1,
                    StencilDepthFailOp: 1,
                    StencilPassOp: 6, // INVERT
                    StencilFunc: 8,   // ALWAYS
                },
            ),
            2 => (
                1,
                D3D12_DEPTH_STENCILOP_DESC {
                    StencilFailOp: 2, // ZERO
                    StencilDepthFailOp: 2,
                    StencilPassOp: 2, // ZERO
                    StencilFunc: 6,   // NOT_EQUAL
                },
            ),
            _ => (
                1,
                D3D12_DEPTH_STENCILOP_DESC {
                    StencilFailOp: 1,
                    StencilDepthFailOp: 1,
                    StencilPassOp: 4, // INCR_SAT
                    StencilFunc: 3,   // EQUAL
                },
            ),
        };

        let mut rtv_formats = [0u32; 8];
        rtv_formats[0] = key.rtv_format;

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
                CullMode: 1, // NONE
                FrontCounterClockwise: 1,
                DepthBias: 0,
                DepthBiasClamp: 0.0,
                SlopeScaledDepthBias: 0.0,
                DepthClipEnable: 1,
                MultisampleEnable: 0,
                AntialiasedLineEnable: 0,
                ForcedSampleCount: 0,
                ConservativeRaster: 0,
            },
            DepthStencilState: D3D12_DEPTH_STENCIL_DESC {
                DepthEnable: 0,
                DepthWriteMask: 0,
                DepthFunc: 8,
                StencilEnable: st_enable,
                StencilReadMask: 0xff,
                StencilWriteMask: 0xff,
                FrontFace: st_op,
                BackFace: st_op,
            },
            InputLayout: input_layout,
            IBStripCutValue: 0,
            PrimitiveTopologyType: D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE,
            NumRenderTargets: 1,
            RTVFormats: rtv_formats,
            DSVFormat: DXGI_FORMAT_D24_UNORM_S8_UINT,
            SampleDesc: DXGI_SAMPLE_DESC {
                Count: 1,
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
    use super::*;
    use crate::overlay::{CMD_FILL_BATCH, CMD_LINE_BATCH, CMD_POINT_BATCH, CMD_POLYLINE_BATCH};
    use crate::software::draw_overlay_software;

    #[repr(C)]
    struct D3D12_COMMAND_QUEUE_DESC {
        Type: u32,
        Priority: i32,
        Flags: u32,
        NodeMask: u32,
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

    #[test]
    fn d3d12_skiko_tearing_proxy_upgrade_and_resize() {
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
                c"psd2live_dh_tearing_test".as_ptr(),
                0x8000_0000,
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
                BufferUsage: 0x20,
                BufferCount: 2,
                Scaling: 0,
                SwapEffect: 4,
                AlphaMode: 0,
                Flags: 0,
            };
            let mut sc1: *mut c_void = ptr::null_mut();
            let hr = create_sc_hwnd(
                factory5,
                queue,
                hwnd,
                &sc_desc,
                ptr::null(),
                ptr::null_mut(),
                &mut sc1,
            );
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

            let get_buf: unsafe extern "system" fn(
                *mut c_void,
                u32,
                *const GUID,
                *mut *mut c_void,
            ) -> HRESULT = std::mem::transmute(vtable_slot(sc3, 9));
            let mut b0: *mut c_void = ptr::null_mut();
            let mut b1: *mut c_void = ptr::null_mut();
            assert!(get_buf(sc3, 0, &IID_ID3D12_RESOURCE, &mut b0) >= 0 && !b0.is_null());
            assert!(get_buf(sc3, 1, &IID_ID3D12_RESOURCE, &mut b1) >= 0 && !b1.is_null());

            let mut fake_dx_device = [0u64; 14];
            fake_dx_device[0] = hwnd as u64;
            fake_dx_device[2] = device as u64;
            fake_dx_device[3] = queue as u64;
            fake_dx_device[6] = device as u64;
            fake_dx_device[7] = sc3 as u64;
            fake_dx_device[8] = queue as u64;
            fake_dx_device[9] = b0 as u64;
            fake_dx_device[10] = b1 as u64;

            let mut probed_dev = 0u64;
            let mut probed_q = 0u64;
            assert!(probe_skiko_d3d12(
                fake_dx_device.as_ptr() as u64,
                hwnd as u64,
                &mut probed_dev,
                &mut probed_q
            ));
            assert_eq!(probed_dev, device as u64);
            assert_eq!(probed_q, queue as u64);

            let upgraded =
                enable_skiko_d3d12_tearing(fake_dx_device.as_mut_ptr() as u64, hwnd as u64);
            if feat_ok {
                assert!(upgraded);
                let wrapped_sc = fake_dx_device[7] as *mut c_void;
                let get_desc1: unsafe extern "system" fn(
                    *mut c_void,
                    *mut DXGI_SWAP_CHAIN_DESC1,
                ) -> HRESULT = std::mem::transmute(vtable_slot(wrapped_sc, 18));
                let mut desc: DXGI_SWAP_CHAIN_DESC1 = std::mem::zeroed();
                assert!(get_desc1(wrapped_sc, &mut desc) >= 0);
                assert_ne!(desc.Flags & DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING, 0);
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
