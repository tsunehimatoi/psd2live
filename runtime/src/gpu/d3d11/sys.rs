//! Direct3D 11 and DXGI raw FFI constants, COM descriptors, uniform structs, dynamic DLL
//! loaders, and low-level COM helper routines.

use std::ffi::{c_char, c_void};
use std::ptr;
use std::sync::OnceLock;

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

// `IDXGIDevice` {54ec77fa-1377-44e6-8c32-88fd5f44c84c}
pub(super) const IID_IDXGIDEVICE: GUID = GUID {
    data1: 0x54ec_77fa,
    data2: 0x1377,
    data3: 0x44e6,
    data4: [0x8c, 0x32, 0x88, 0xfd, 0x5f, 0x44, 0xc8, 0x4c],
};

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(super) struct LUID {
    pub(super) LowPart: u32,
    pub(super) HighPart: i32,
}

#[repr(C)]
pub(super) struct DXGI_ADAPTER_DESC {
    pub(super) Description: [u16; 128],
    pub(super) VendorId: u32,
    pub(super) DeviceId: u32,
    pub(super) SubSysId: u32,
    pub(super) Revision: u32,
    pub(super) DedicatedVideoMemory: usize,
    pub(super) DedicatedSystemMemory: usize,
    pub(super) SharedSystemMemory: usize,
    pub(super) AdapterLuid: LUID,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct DXGI_SAMPLE_DESC {
    pub(super) Count: u32,
    pub(super) Quality: u32,
}

// DXGI_FORMAT values
pub(super) const DXGI_FORMAT_R32G32_FLOAT: u32 = 16;
pub(super) const DXGI_FORMAT_R32_UINT: u32 = 42;
pub(super) const DXGI_FORMAT_D24_UNORM_S8_UINT: u32 = 45;
pub(super) const DXGI_FORMAT_B8G8R8A8_UNORM: u32 = 87;

// D3D11CreateDevice constants
const D3D_DRIVER_TYPE_HARDWARE: u32 = 1;
const D3D_DRIVER_TYPE_WARP: u32 = 5;
pub(super) const D3D_FEATURE_LEVEL_11_0: u32 = 0xb000;
const D3D11_SDK_VERSION: u32 = 7;
const D3D11_CREATE_DEVICE_BGRA_SUPPORT: u32 = 0x20;
pub(super) const D3D11_DEVICE_CONTEXT_IMMEDIATE: u32 = 0;

// D3D11 pipeline & resource limits (from Windows SDK `d3d11.h`)
pub(super) const D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION: u32 = 16384;
pub(super) const D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT: usize = 8;
pub(super) const D3D11_VIEWPORT_AND_SCISSORRECT_OBJECT_COUNT_PER_PIPELINE: usize = 16;
pub(super) const D3D11_SO_BUFFER_SLOT_COUNT: usize = 4;
pub(super) const D3D11_SHADER_MAX_INTERFACES: usize = 253;
pub(super) const MAX_BUFFER_BYTES: u32 = 1 << 30;

// D3D11 usage, bind, CPU access, map, clear, and topology constants
pub(super) const D3D11_USAGE_DEFAULT: u32 = 0;
pub(super) const D3D11_USAGE_IMMUTABLE: u32 = 1;
pub(super) const D3D11_USAGE_DYNAMIC: u32 = 2;
pub(super) const D3D11_USAGE_STAGING: u32 = 3;

pub(super) const D3D11_BIND_VERTEX_BUFFER: u32 = 0x1;
pub(super) const D3D11_BIND_INDEX_BUFFER: u32 = 0x2;
pub(super) const D3D11_BIND_CONSTANT_BUFFER: u32 = 0x4;
pub(super) const D3D11_BIND_SHADER_RESOURCE: u32 = 0x8;
pub(super) const D3D11_BIND_RENDER_TARGET: u32 = 0x20;
pub(super) const D3D11_BIND_DEPTH_STENCIL: u32 = 0x40;

pub(super) const D3D11_CPU_ACCESS_WRITE: u32 = 0x10000;
pub(super) const D3D11_CPU_ACCESS_READ: u32 = 0x20000;

pub(super) const D3D11_MAP_READ: u32 = 1;
pub(super) const D3D11_MAP_WRITE_DISCARD: u32 = 4;
pub(super) const D3D11_MAP_WRITE_NO_OVERWRITE: u32 = 5;

pub(super) const D3D11_SRV_DIMENSION_TEXTURE2D: u32 = 4;
pub(super) const D3D11_CLEAR_STENCIL: u32 = 0x2;

pub(super) const D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST: u32 = 4;

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_BUFFER_DESC {
    pub(super) ByteWidth: u32,
    pub(super) Usage: u32,
    pub(super) BindFlags: u32,
    pub(super) CPUAccessFlags: u32,
    pub(super) MiscFlags: u32,
    pub(super) StructureByteStride: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_TEXTURE2D_DESC {
    pub(super) Width: u32,
    pub(super) Height: u32,
    pub(super) MipLevels: u32,
    pub(super) ArraySize: u32,
    pub(super) Format: u32,
    pub(super) SampleDesc: DXGI_SAMPLE_DESC,
    pub(super) Usage: u32,
    pub(super) BindFlags: u32,
    pub(super) CPUAccessFlags: u32,
    pub(super) MiscFlags: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_SUBRESOURCE_DATA {
    pub(super) pSysMem: *const c_void,
    pub(super) SysMemPitch: u32,
    pub(super) SysMemSlicePitch: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_MAPPED_SUBRESOURCE {
    pub(super) pData: *mut c_void,
    pub(super) RowPitch: u32,
    pub(super) DepthPitch: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_INPUT_ELEMENT_DESC {
    pub(super) SemanticName: *const c_char,
    pub(super) SemanticIndex: u32,
    pub(super) Format: u32,
    pub(super) InputSlot: u32,
    pub(super) AlignedByteOffset: u32,
    pub(super) InputSlotClass: u32,
    pub(super) InstanceDataStepRate: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_RENDER_TARGET_BLEND_DESC {
    pub(super) BlendEnable: BOOL,
    pub(super) SrcBlend: u32,
    pub(super) DestBlend: u32,
    pub(super) BlendOp: u32,
    pub(super) SrcBlendAlpha: u32,
    pub(super) DestBlendAlpha: u32,
    pub(super) BlendOpAlpha: u32,
    pub(super) RenderTargetWriteMask: u8,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_BLEND_DESC {
    pub(super) AlphaToCoverageEnable: BOOL,
    pub(super) IndependentBlendEnable: BOOL,
    pub(super) RenderTarget: [D3D11_RENDER_TARGET_BLEND_DESC; 8],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_RASTERIZER_DESC {
    pub(super) FillMode: u32,
    pub(super) CullMode: u32,
    pub(super) FrontCounterClockwise: BOOL,
    pub(super) DepthBias: i32,
    pub(super) DepthBiasClamp: f32,
    pub(super) SlopeScaledDepthBias: f32,
    pub(super) DepthClipEnable: BOOL,
    pub(super) ScissorEnable: BOOL,
    pub(super) MultisampleEnable: BOOL,
    pub(super) AntialiasedLineEnable: BOOL,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_DEPTH_STENCILOP_DESC {
    pub(super) StencilFailOp: u32,
    pub(super) StencilDepthFailOp: u32,
    pub(super) StencilPassOp: u32,
    pub(super) StencilFunc: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_DEPTH_STENCIL_DESC {
    pub(super) DepthEnable: BOOL,
    pub(super) DepthWriteMask: u32,
    pub(super) DepthFunc: u32,
    pub(super) StencilEnable: BOOL,
    pub(super) StencilReadMask: u8,
    pub(super) StencilWriteMask: u8,
    pub(super) FrontFace: D3D11_DEPTH_STENCILOP_DESC,
    pub(super) BackFace: D3D11_DEPTH_STENCILOP_DESC,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_SAMPLER_DESC {
    pub(super) Filter: u32,
    pub(super) AddressU: u32,
    pub(super) AddressV: u32,
    pub(super) AddressW: u32,
    pub(super) MipLODBias: f32,
    pub(super) MaxAnisotropy: u32,
    pub(super) ComparisonFunc: u32,
    pub(super) BorderColor: [f32; 4],
    pub(super) MinLOD: f32,
    pub(super) MaxLOD: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_SHADER_RESOURCE_VIEW_DESC {
    pub(super) Format: u32,
    pub(super) ViewDimension: u32,
    pub(super) u: [u32; 4], // D3D11_TEX2D_SRV uses u[0] = MostDetailedMip, u[1] = MipLevels
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_VIEWPORT {
    pub(super) TopLeftX: f32,
    pub(super) TopLeftY: f32,
    pub(super) Width: f32,
    pub(super) Height: f32,
    pub(super) MinDepth: f32,
    pub(super) MaxDepth: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_RECT {
    pub(super) left: i32,
    pub(super) top: i32,
    pub(super) right: i32,
    pub(super) bottom: i32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D11_BOX {
    pub(super) left: u32,
    pub(super) top: u32,
    pub(super) front: u32,
    pub(super) right: u32,
    pub(super) bottom: u32,
    pub(super) back: u32,
}

// Compile-time ABI layout verification against Windows SDK `d3d11.h`.
const _: () = {
    assert!(std::mem::size_of::<D3D11_BUFFER_DESC>() == 24);
    assert!(std::mem::size_of::<D3D11_TEXTURE2D_DESC>() == 44);
    assert!(std::mem::size_of::<D3D11_RENDER_TARGET_BLEND_DESC>() == 32);
    assert!(std::mem::size_of::<D3D11_BLEND_DESC>() == 264);
    assert!(std::mem::size_of::<D3D11_RASTERIZER_DESC>() == 40);
    assert!(std::mem::size_of::<D3D11_DEPTH_STENCILOP_DESC>() == 16);
    assert!(std::mem::size_of::<D3D11_DEPTH_STENCIL_DESC>() == 52);
    assert!(std::mem::size_of::<D3D11_SAMPLER_DESC>() == 52);
    assert!(std::mem::size_of::<D3D11_SHADER_RESOURCE_VIEW_DESC>() == 24);
    assert!(std::mem::size_of::<D3D11_VIEWPORT>() == 24);
    assert!(std::mem::size_of::<D3D11_RECT>() == 16);
    assert!(std::mem::size_of::<D3D11_BOX>() == 24);
};

#[cfg(target_pointer_width = "64")]
const _: () = {
    assert!(std::mem::size_of::<D3D11_SUBRESOURCE_DATA>() == 16);
    assert!(std::mem::size_of::<D3D11_MAPPED_SUBRESOURCE>() == 16);
    assert!(std::mem::size_of::<DXGI_ADAPTER_DESC>() == 304);
};

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct MeshUniforms {
    pub(super) transform: [f32; 4],
    pub(super) target_size: [f32; 2],
    pub(super) _pad0: [f32; 2],
    pub(super) solid_rgba: [f32; 4],
    pub(super) mult_opacity: [f32; 4],
    pub(super) screen_flags: [f32; 4],
    pub(super) shader_kind: i32,
    pub(super) flip_y: i32,
    pub(super) _pad1: i32,
    pub(super) _pad2: i32,
    pub(super) homog_row0: [f32; 4],
    pub(super) homog_row1: [f32; 4],
    pub(super) homog_row2: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct CompositeUniforms {
    pub(super) color_mode: i32,
    pub(super) alpha_mode: i32,
    pub(super) use_mask: i32,
    pub(super) invert_mask: i32,
    pub(super) mult_opacity: [f32; 4],
    pub(super) screen_pad: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct DownsampleUniforms {
    pub(super) inv_src_size: [f32; 2],
    pub(super) _pad: [f32; 2],
}

pub(super) const CB_BYTE_WIDTH: u32 = 256;

const _: () = {
    assert!(std::mem::size_of::<MeshUniforms>() == 144);
    assert!(std::mem::size_of::<MeshUniforms>() <= CB_BYTE_WIDTH as usize);
    assert!(std::mem::size_of::<CompositeUniforms>() == 48);
    assert!(std::mem::size_of::<DownsampleUniforms>() == 16);
};

#[cfg(not(p2l_precompiled_d3d12_shaders))]
pub(super) const HLSL_SOURCE: &str = include_str!("../p2l_d3d12.hlsl");

const LOAD_LIBRARY_SEARCH_SYSTEM32: u32 = 0x0000_0800;

#[link(name = "kernel32", kind = "dylib")]
extern "system" {
    fn LoadLibraryExA(lpLibFileName: *const c_char, hFile: *mut c_void, dwFlags: u32) -> *mut c_void;
    fn GetProcAddress(hModule: *mut c_void, lpProcName: *const c_char) -> *mut c_void;
}

type D3D11CreateDeviceFn = unsafe extern "system" fn(
    pAdapter: *mut c_void,
    DriverType: u32,
    Software: *mut c_void,
    Flags: u32,
    pFeatureLevels: *const u32,
    FeatureLevels: u32,
    SDKVersion: u32,
    ppDevice: *mut *mut c_void,
    pFeatureLevel: *mut u32,
    ppImmediateContext: *mut *mut c_void,
) -> HRESULT;

static D3D11_CREATE_DEVICE: OnceLock<Result<D3D11CreateDeviceFn, &'static str>> = OnceLock::new();

fn get_d3d11_create_device() -> Result<D3D11CreateDeviceFn, String> {
    (*D3D11_CREATE_DEVICE.get_or_init(|| unsafe {
        let dll = LoadLibraryExA(c"d3d11.dll".as_ptr(), std::ptr::null_mut(), LOAD_LIBRARY_SEARCH_SYSTEM32);
        if dll.is_null() {
            return Err("d3d11.dll unavailable on this Windows system");
        }
        let proc = GetProcAddress(dll, c"D3D11CreateDevice".as_ptr());
        if proc.is_null() {
            return Err("D3D11CreateDevice entry point missing in d3d11.dll");
        }
        Ok(std::mem::transmute::<*mut c_void, D3D11CreateDeviceFn>(proc))
    }))
    .map_err(str::to_string)
}

#[cfg(any(not(p2l_precompiled_d3d12_shaders), test))]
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

#[cfg(any(not(p2l_precompiled_d3d12_shaders), test))]
static D3D_COMPILE: OnceLock<Result<D3DCompileFn, &'static str>> = OnceLock::new();

#[cfg(any(not(p2l_precompiled_d3d12_shaders), test))]
pub(super) fn get_d3d_compile() -> Result<D3DCompileFn, String> {
    (*D3D_COMPILE.get_or_init(|| unsafe {
        let d3dc = LoadLibraryExA(c"d3dcompiler_47.dll".as_ptr(), std::ptr::null_mut(), LOAD_LIBRARY_SEARCH_SYSTEM32);
        if d3dc.is_null() {
            return Err("d3dcompiler_47.dll unavailable on this Windows system");
        }
        let compile_ptr = GetProcAddress(d3dc, c"D3DCompile".as_ptr());
        if compile_ptr.is_null() {
            return Err("D3DCompile entry point missing in d3dcompiler_47.dll");
        }
        Ok(std::mem::transmute::<*mut c_void, D3DCompileFn>(compile_ptr))
    }))
    .map_err(str::to_string)
}

#[inline]
pub(super) fn f32_slice_as_bytes(slice: &[f32]) -> Option<&[u8]> {
    let byte_len = slice.len().checked_mul(std::mem::size_of::<f32>())?;
    Some(unsafe { std::slice::from_raw_parts(slice.as_ptr() as *const u8, byte_len) })
}

#[inline]
pub(super) fn u32_slice_as_bytes(slice: &[u32]) -> Option<&[u8]> {
    let byte_len = slice.len().checked_mul(std::mem::size_of::<u32>())?;
    Some(unsafe { std::slice::from_raw_parts(slice.as_ptr() as *const u8, byte_len) })
}

#[inline]
pub(super) fn rect_to_d3d11(rect: [u32; 4]) -> D3D11_RECT {
    let left = rect[0].min(i32::MAX as u32) as i32;
    let top = rect[1].min(i32::MAX as u32) as i32;
    let right = rect[0].saturating_add(rect[2]).min(i32::MAX as u32) as i32;
    let bottom = rect[1].saturating_add(rect[3]).min(i32::MAX as u32) as i32;
    D3D11_RECT {
        left,
        top,
        right,
        bottom,
    }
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

#[cfg(any(not(p2l_precompiled_d3d12_shaders), test))]
pub(super) unsafe fn blob_bytes(blob: *mut c_void) -> (*const c_void, usize) {
    let ptr_f: unsafe extern "system" fn(*mut c_void) -> *mut c_void =
        std::mem::transmute(vtable_slot(blob, 3));
    let len_f: unsafe extern "system" fn(*mut c_void) -> usize =
        std::mem::transmute(vtable_slot(blob, 4));
    (ptr_f(blob) as *const c_void, len_f(blob))
}

pub(super) unsafe fn create_standalone_d3d11_device() -> Result<(*mut c_void, *mut c_void), String> {
    let create_fn = get_d3d11_create_device()?;
    let levels = [D3D_FEATURE_LEVEL_11_0];
    let mut last_hr = 0i32;
    for driver_type in [D3D_DRIVER_TYPE_HARDWARE, D3D_DRIVER_TYPE_WARP] {
        let mut device: *mut c_void = ptr::null_mut();
        let mut context: *mut c_void = ptr::null_mut();
        let mut actual_level: u32 = 0;
        let hr = create_fn(
            ptr::null_mut(),
            driver_type,
            ptr::null_mut(),
            D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            levels.as_ptr(),
            levels.len() as u32,
            D3D11_SDK_VERSION,
            &mut device,
            &mut actual_level,
            &mut context,
        );
        if hr >= 0 && !device.is_null() && !context.is_null() {
            return Ok((device, context));
        }
        com_release(context);
        com_release(device);
        last_hr = hr;
    }
    Err(format!(
        "D3D11CreateDevice failed for both hardware and WARP (FL 11.0): HRESULT 0x{:08x}",
        last_hr as u32
    ))
}
