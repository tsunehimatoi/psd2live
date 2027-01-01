//! Windows Direct3D 12 Skiko window interop (probe + `TearingSwapChain3` COM proxy)
//! and standalone zero-copy GPU editor overlay renderer.

#![allow(non_snake_case, non_camel_case_types, clippy::too_many_arguments)]

mod interop;
mod renderer;
mod resources;

pub use interop::{enable_skiko_d3d12_tearing, probe_skiko_d3d12};
pub use renderer::D3d12Overlay;

use std::ffi::{c_char, c_void};

pub(super) type HRESULT = i32;
pub(super) type BOOL = i32;

#[repr(C)]
#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) struct GUID {
    pub(super) data1: u32,
    pub(super) data2: u16,
    pub(super) data3: u16,
    pub(super) data4: [u8; 8],
}

pub(super) const IID_IUNKNOWN: GUID = GUID {
    data1: 0x0000_0000,
    data2: 0x0000,
    data3: 0x0000,
    data4: [0xc0, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x46],
};
pub(super) const IID_IDXGIOBJECT: GUID = GUID {
    data1: 0xaec2_2fb8,
    data2: 0x76f3,
    data3: 0x4639,
    data4: [0x9b, 0xe0, 0x28, 0xeb, 0x43, 0xa6, 0x7a, 0x2e],
};
pub(super) const IID_IDXGIDEVICESUBOBJECT: GUID = GUID {
    data1: 0x3d3e_0379,
    data2: 0xf9de,
    data3: 0x4d58,
    data4: [0xbb, 0x6c, 0x18, 0xd6, 0x29, 0x92, 0xf1, 0xa6],
};
pub(super) const IID_IDXGISWAPCHAIN: GUID = GUID {
    data1: 0x310d_36a0,
    data2: 0xd2e7,
    data3: 0x4c0a,
    data4: [0xaa, 0x04, 0x6a, 0x9d, 0x23, 0xb8, 0x88, 0x6a],
};
pub(super) const IID_IDXGISWAPCHAIN1: GUID = GUID {
    data1: 0x790a_45f7,
    data2: 0x0d42,
    data3: 0x4876,
    data4: [0x98, 0x3a, 0x0a, 0x55, 0xcf, 0xe6, 0xf4, 0xaa],
};
pub(super) const IID_IDXGISWAPCHAIN2: GUID = GUID {
    data1: 0xa8be_2ac4,
    data2: 0x199f,
    data3: 0x4946,
    data4: [0xb3, 0x31, 0x79, 0x59, 0x9f, 0xb9, 0x8d, 0xe7],
};
pub(super) const IID_IDXGISWAPCHAIN3: GUID = GUID {
    data1: 0x94d9_9bdb,
    data2: 0xf1f8,
    data3: 0x4ab0,
    data4: [0xb2, 0x36, 0x7d, 0xa0, 0x17, 0x0e, 0xda, 0xb1],
};
pub(super) const IID_ID3D12_DEVICE: GUID = GUID {
    data1: 0x1898_19f1,
    data2: 0x1db6,
    data3: 0x4b57,
    data4: [0xbe, 0x54, 0x18, 0x21, 0x33, 0x9b, 0x85, 0xf7],
};
pub(super) const IID_ID3D12_COMMAND_QUEUE: GUID = GUID {
    data1: 0x0ec8_70a6,
    data2: 0x5d7e,
    data3: 0x4c22,
    data4: [0x8c, 0xfc, 0x5b, 0xaa, 0xe0, 0x76, 0x16, 0xed],
};
pub(super) const IID_ID3D12_COMMAND_ALLOCATOR: GUID = GUID {
    data1: 0x6102_dee4,
    data2: 0xaf59,
    data3: 0x4b09,
    data4: [0xb9, 0x99, 0xb4, 0x4d, 0x73, 0xf0, 0x9b, 0x24],
};
pub(super) const IID_ID3D12_GRAPHICS_COMMAND_LIST: GUID = GUID {
    data1: 0x5b16_0d0f,
    data2: 0xac1b,
    data3: 0x4185,
    data4: [0x8b, 0xa8, 0xb3, 0xae, 0x42, 0xa5, 0xa4, 0x55],
};
pub(super) const IID_ID3D12_DESCRIPTOR_HEAP: GUID = GUID {
    data1: 0x8efb_471d,
    data2: 0x616c,
    data3: 0x4f49,
    data4: [0x90, 0xf7, 0x12, 0x7b, 0xb7, 0x63, 0xfa, 0x51],
};
pub(super) const IID_ID3D12_RESOURCE: GUID = GUID {
    data1: 0x6964_42be,
    data2: 0xa72e,
    data3: 0x4059,
    data4: [0xbc, 0x79, 0x5b, 0x5c, 0x98, 0x04, 0x0f, 0xad],
};
pub(super) const IID_ID3D12_ROOT_SIGNATURE: GUID = GUID {
    data1: 0xc54a_6b66,
    data2: 0x72df,
    data3: 0x4ee8,
    data4: [0x8b, 0xe5, 0xa9, 0x46, 0xa1, 0x42, 0x92, 0x14],
};
pub(super) const IID_ID3D12_PIPELINE_STATE: GUID = GUID {
    data1: 0x765a_30f3,
    data2: 0xf624,
    data3: 0x4c6f,
    data4: [0xa8, 0x28, 0xac, 0xe9, 0x48, 0x62, 0x24, 0x45],
};
pub(super) const IID_ID3D12_FENCE: GUID = GUID {
    data1: 0x0a75_3dcf,
    data2: 0xc4d8,
    data3: 0x4b91,
    data4: [0xad, 0xf6, 0xbe, 0x5a, 0x60, 0xd9, 0x5a, 0x76],
};
pub(super) const IID_IDXGIFACTORY5: GUID = GUID {
    data1: 0x7632_e1f5,
    data2: 0xee65,
    data3: 0x4dca,
    data4: [0x87, 0xfd, 0x84, 0xcd, 0x75, 0xf8, 0x83, 0x8d],
};

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct DXGI_SAMPLE_DESC {
    pub(super) Count: u32,
    pub(super) Quality: u32,
}

pub(super) const DXGI_FORMAT_R8G8B8A8_UNORM: u32 = 28;
pub(super) const D3D12_COMMAND_LIST_TYPE_DIRECT: u32 = 0;
pub(super) const D3D12_RESOURCE_STATE_COMMON: u32 = 0;

#[link(name = "kernel32", kind = "dylib")]
extern "system" {
    pub(super) fn CreateEventA(
        lpEventAttributes: *mut c_void,
        bManualReset: BOOL,
        bInitialState: BOOL,
        lpName: *const c_char,
    ) -> *mut c_void;
    pub(super) fn WaitForSingleObject(hHandle: *mut c_void, dwMilliseconds: u32) -> u32;
    pub(super) fn CloseHandle(hObject: *mut c_void) -> BOOL;
}

#[inline]
pub(super) unsafe fn vtable_slot(com_ptr: *mut c_void, index: usize) -> *const c_void {
    let vtbl = *(com_ptr as *const *const *const c_void);
    *vtbl.add(index)
}

#[inline]
pub(super) unsafe fn com_add_ref(com_ptr: *mut c_void) {
    if !com_ptr.is_null() {
        let f: unsafe extern "system" fn(*mut c_void) -> u32 =
            std::mem::transmute(vtable_slot(com_ptr, 1));
        f(com_ptr);
    }
}

#[inline]
pub(super) unsafe fn com_release(com_ptr: *mut c_void) {
    if !com_ptr.is_null() {
        let f: unsafe extern "system" fn(*mut c_void) -> u32 =
            std::mem::transmute(vtable_slot(com_ptr, 2));
        f(com_ptr);
    }
}

#[inline]
pub(super) unsafe fn com_release_ret(com_ptr: *mut c_void) -> u32 {
    if !com_ptr.is_null() {
        let f: unsafe extern "system" fn(*mut c_void) -> u32 =
            std::mem::transmute(vtable_slot(com_ptr, 2));
        f(com_ptr)
    } else {
        0
    }
}

#[cfg(test)]
pub(super) unsafe fn create_hw_device_and_queue() -> Option<(*mut c_void, *mut c_void)> {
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

    let mut device: *mut c_void = std::ptr::null_mut();
    if D3D12CreateDevice(
        std::ptr::null_mut(),
        0xb000,
        &IID_ID3D12_DEVICE,
        &mut device,
    ) < 0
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
    let mut queue: *mut c_void = std::ptr::null_mut();
    if create_queue(device, &qd, &IID_ID3D12_COMMAND_QUEUE, &mut queue) < 0 || queue.is_null() {
        com_release(device);
        return None;
    }
    Some((device, queue))
}
