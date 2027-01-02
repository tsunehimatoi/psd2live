//! COM memory validation, Skiko Direct3D 12 device probing, and the in-place
//! `TearingSwapChain3` DXGI swap-chain proxy.

use super::{
    com_add_ref, com_release, com_release_ret, vtable_slot, CloseHandle, CreateEventA,
    WaitForSingleObject, BOOL, DXGI_SAMPLE_DESC, GUID, HRESULT, IID_ID3D12_COMMAND_QUEUE,
    IID_ID3D12_DEVICE, IID_ID3D12_FENCE, IID_ID3D12_RESOURCE, IID_IDXGIDEVICESUBOBJECT,
    IID_IDXGIFACTORY5, IID_IDXGIOBJECT, IID_IDXGISWAPCHAIN, IID_IDXGISWAPCHAIN1,
    IID_IDXGISWAPCHAIN2, IID_IDXGISWAPCHAIN3, IID_IUNKNOWN,
};
use std::ffi::c_void;
use std::ptr;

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

#[link(name = "kernel32", kind = "dylib")]
extern "system" {
    fn VirtualQuery(
        lpAddress: *const c_void,
        lpBuffer: *mut MEMORY_BASIC_INFORMATION,
        dwLength: usize,
    ) -> usize;
}

#[link(name = "user32", kind = "dylib")]
extern "system" {
    fn IsWindow(hWnd: *mut c_void) -> BOOL;
}

#[link(name = "dxgi", kind = "dylib")]
extern "system" {
    fn CreateDXGIFactory1(riid: *const GUID, ppFactory: *mut *mut c_void) -> HRESULT;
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

struct SkikoD3d12Layout {
    hwnd: *mut c_void,
    device: u64,
    queue: u64,
    swap_chain_idx: Option<usize>,
}

unsafe fn verify_queue_belongs_to_device(device: usize, queue: usize) -> bool {
    // ID3D12DeviceChild::GetDevice is vtable slot 7 on ID3D12CommandQueue.
    let get_dev: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(queue as *mut c_void, 7));
    let mut out: *mut c_void = ptr::null_mut();
    let hr = get_dev(queue as *mut c_void, &IID_ID3D12_DEVICE, &mut out);
    if hr == 0 && !out.is_null() {
        let matches = out as usize == device;
        com_release(out);
        matches
    } else {
        false
    }
}

unsafe fn locate_skiko_d3d12_layout(
    directx_device_ptr: u64,
    expected_hwnd: u64,
) -> Option<SkikoD3d12Layout> {
    let addr = directx_device_ptr as usize;
    if addr == 0 || (addr & 0x7) != 0 {
        return None;
    }
    if !is_readable_range(addr, 72) {
        return None;
    }
    let words = std::slice::from_raw_parts(addr as *const u64, 9);
    let hwnd = words[0];
    if hwnd == 0 || (expected_hwnd != 0 && hwnd != expected_hwnd) {
        return None;
    }
    if IsWindow(hwnd as *mut c_void) == 0 {
        return None;
    }

    // Skiko 0.156+ DirectXDevice layout:
    //   [0] hWnd, [1] adapter, [2] device, [3] swapChain, [4] queue, [5..6] buffers[2]
    let dev_new = words[2];
    let queue_new = words[4];
    if dev_new != 0
        && queue_new != 0
        && verify_com_iid(dev_new as usize, &IID_ID3D12_DEVICE)
        && verify_com_iid(queue_new as usize, &IID_ID3D12_COMMAND_QUEUE)
        && verify_queue_belongs_to_device(dev_new as usize, queue_new as usize)
    {
        let sc_idx = if words[3] != 0 && verify_com_iid(words[3] as usize, &IID_IDXGISWAPCHAIN3) {
            Some(3)
        } else {
            None
        };
        return Some(SkikoD3d12Layout {
            hwnd: hwnd as *mut c_void,
            device: dev_new,
            queue: queue_new,
            swap_chain_idx: sc_idx,
        });
    }

    // Legacy Skiko <= 0.150 DirectXDevice layout (embedded GrD3DBackendContext):
    //   [0] hWnd, [2]==[6] device, [3]==[8] queue, [7] swapChain, [9..10] buffers[2]
    let dev_old = words[2];
    let queue_old = words[3];
    if dev_old != 0
        && queue_old != 0
        && dev_old == words[6]
        && queue_old == words[8]
        && verify_com_iid(dev_old as usize, &IID_ID3D12_DEVICE)
        && verify_com_iid(queue_old as usize, &IID_ID3D12_COMMAND_QUEUE)
    {
        let sc_idx = if words[7] != 0 && verify_com_iid(words[7] as usize, &IID_IDXGISWAPCHAIN3) {
            Some(7)
        } else {
            None
        };
        return Some(SkikoD3d12Layout {
            hwnd: hwnd as *mut c_void,
            device: dev_old,
            queue: queue_old,
            swap_chain_idx: sc_idx,
        });
    }

    None
}

/// Safely probes Skiko's C++ `DirectXDevice` struct (`Direct3DRenderer.device` / legacy
/// `Direct3DRedrawer.device`) with memory, HWND, COM IID, and device-ownership validation.
pub fn probe_skiko_d3d12(
    directx_device_ptr: u64,
    expected_hwnd: u64,
    out_device: &mut u64,
    out_queue: &mut u64,
) -> bool {
    let Some(layout) = (unsafe { locate_skiko_d3d12_layout(directx_device_ptr, expected_hwnd) })
    else {
        return false;
    };
    *out_device = layout.device;
    *out_queue = layout.queue;
    true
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
    let Some(layout) = (unsafe { locate_skiko_d3d12_layout(directx_device_ptr, expected_hwnd) })
    else {
        return false;
    };
    let Some(sc_idx) = layout.swap_chain_idx else {
        return false;
    };
    let dev_u64 = layout.device;
    let queue_u64 = layout.queue;
    let hwnd = layout.hwnd;
    let addr = directx_device_ptr as usize;
    unsafe {
        if !is_writable_range(addr, (sc_idx + 1) * 8) {
            return false;
        }
        let sc_u64 = *((addr as *const u64).add(sc_idx));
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

        let mut buf_match: Option<(usize, bool, bool)> = None;
        for idx in (sc_idx + 1)..16usize {
            if !is_readable_range(addr + idx * 8, 16) || !is_writable_range(addr + idx * 8, 16) {
                break;
            }
            let p0 = *((addr as *const u64).add(idx));
            let p1 = *((addr as *const u64).add(idx + 1));
            let has_b0 = p0 == b0_addr;
            let has_b1 = p1 == b1_addr;
            // Skiko lazily populates buffers[i] on first getDirectXBackBuffer(i), so after frame 1
            // one slot may still be null while the other holds the acquired backbuffer.
            if (has_b0 || has_b1) && (has_b0 || p0 == 0) && (has_b1 || p1 == 0) {
                buf_match = Some((idx, has_b0, has_b1));
                break;
            }
        }
        let Some((b_idx, had_b0, had_b1)) = buf_match else {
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
        ptr::write(slots.add(sc_idx), 0);
        if had_b0 {
            com_release(b0_addr as *mut c_void);
        }
        if had_b1 {
            com_release(b1_addr as *mut c_void);
        }
        let rem = com_release_ret(old_sc);
        if rem != 0 {
            com_add_ref(old_sc);
            if had_b0 {
                let mut rb0: *mut c_void = ptr::null_mut();
                let _ = get_buf(old_sc, 0, &IID_ID3D12_RESOURCE, &mut rb0);
                ptr::write(slots.add(b_idx), rb0 as u64);
            }
            if had_b1 {
                let mut rb1: *mut c_void = ptr::null_mut();
                let _ = get_buf(old_sc, 1, &IID_ID3D12_RESOURCE, &mut rb1);
                ptr::write(slots.add(b_idx + 1), rb1 as u64);
            }
            ptr::write(slots.add(sc_idx), old_sc as u64);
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
        if had_b0 {
            let mut nb0: *mut c_void = ptr::null_mut();
            let _ = new_get_buf(real_sc3, 0, &IID_ID3D12_RESOURCE, &mut nb0);
            ptr::write(slots.add(b_idx), nb0 as u64);
        }
        if had_b1 {
            let mut nb1: *mut c_void = ptr::null_mut();
            let _ = new_get_buf(real_sc3, 1, &IID_ID3D12_RESOURCE, &mut nb1);
            ptr::write(slots.add(b_idx + 1), nb1 as u64);
        }

        let installed_sc = if tearing_enabled {
            TearingSwapChain3::wrap(real_sc3)
        } else {
            real_sc3
        };
        ptr::write(slots.add(sc_idx), installed_sc as u64);
        tearing_enabled
    }
}

#[cfg(test)]
mod tests {
    use super::super::{create_hw_device_and_queue, DXGI_FORMAT_R8G8B8A8_UNORM};
    use super::*;
    use std::ffi::c_char;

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

            // Skiko 0.156+ DirectXDevice layout:
            //   [0] hWnd, [1] adapter, [2] device, [3] swapChain, [4] queue, [5..6] buffers[2]
            // Test with only buffers[0] populated (lazy backbuffer acquisition on frame 1).
            let mut factory5_b: *mut c_void = ptr::null_mut();
            if CreateDXGIFactory1(&IID_IDXGIFACTORY5, &mut factory5_b) >= 0 && !factory5_b.is_null() {
                let create_sc_b: unsafe extern "system" fn(
                    *mut c_void,
                    *mut c_void,
                    *mut c_void,
                    *const DXGI_SWAP_CHAIN_DESC1,
                    *const c_void,
                    *mut c_void,
                    *mut *mut c_void,
                ) -> HRESULT = std::mem::transmute(vtable_slot(factory5_b, 15));
                let mut sc1_b: *mut c_void = ptr::null_mut();
                let hr_b = create_sc_b(
                    factory5_b,
                    queue,
                    hwnd,
                    &sc_desc,
                    ptr::null(),
                    ptr::null_mut(),
                    &mut sc1_b,
                );
                com_release(factory5_b);
                if hr_b >= 0 && !sc1_b.is_null() {
                    let qi_b: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
                        std::mem::transmute(vtable_slot(sc1_b, 0));
                    let mut sc3_b: *mut c_void = ptr::null_mut();
                    assert!(qi_b(sc1_b, &IID_IDXGISWAPCHAIN3, &mut sc3_b) >= 0 && !sc3_b.is_null());
                    com_release(sc1_b);
                    let get_buf_b: unsafe extern "system" fn(
                        *mut c_void,
                        u32,
                        *const GUID,
                        *mut *mut c_void,
                    ) -> HRESULT = std::mem::transmute(vtable_slot(sc3_b, 9));
                    let mut b0_b: *mut c_void = ptr::null_mut();
                    assert!(get_buf_b(sc3_b, 0, &IID_ID3D12_RESOURCE, &mut b0_b) >= 0 && !b0_b.is_null());

                    let mut skiko156_device = [0u64; 15];
                    skiko156_device[0] = hwnd as u64;
                    skiko156_device[2] = device as u64;
                    skiko156_device[3] = sc3_b as u64;
                    skiko156_device[4] = queue as u64;
                    skiko156_device[5] = b0_b as u64;
                    skiko156_device[6] = 0;

                    let mut probed_dev_b = 0u64;
                    let mut probed_q_b = 0u64;
                    assert!(probe_skiko_d3d12(
                        skiko156_device.as_ptr() as u64,
                        hwnd as u64,
                        &mut probed_dev_b,
                        &mut probed_q_b
                    ));
                    assert_eq!(probed_dev_b, device as u64);
                    assert_eq!(probed_q_b, queue as u64);

                    let upgraded_b = enable_skiko_d3d12_tearing(
                        skiko156_device.as_mut_ptr() as u64,
                        hwnd as u64,
                    );
                    if feat_ok {
                        assert!(upgraded_b);
                        let wrapped_sc_b = skiko156_device[3] as *mut c_void;
                        let get_desc1_b: unsafe extern "system" fn(
                            *mut c_void,
                            *mut DXGI_SWAP_CHAIN_DESC1,
                        ) -> HRESULT = std::mem::transmute(vtable_slot(wrapped_sc_b, 18));
                        let mut desc_b: DXGI_SWAP_CHAIN_DESC1 = std::mem::zeroed();
                        assert!(get_desc1_b(wrapped_sc_b, &mut desc_b) >= 0);
                        assert_ne!(desc_b.Flags & DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING, 0);
                        assert_ne!(skiko156_device[5], 0);
                        assert_eq!(skiko156_device[6], 0);
                    }
                    if skiko156_device[5] != 0 {
                        com_release(skiko156_device[5] as *mut c_void);
                    }
                    if skiko156_device[6] != 0 {
                        com_release(skiko156_device[6] as *mut c_void);
                    }
                    if skiko156_device[3] != 0 {
                        com_release(skiko156_device[3] as *mut c_void);
                    }
                }
            }
            DestroyWindow(hwnd);
            com_release(queue);
            com_release(device);
        }
    }
}
