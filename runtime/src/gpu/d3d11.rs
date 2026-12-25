//! Native Windows Direct3D 11 `GpuBackend` (`P2L_GPU_BACKEND_D3D11`) with zero external crate
//! dependencies. Supports both zero-copy host sharing (`ID3D11Device*` + `ID3D11DeviceContext*`)
//! and standalone hardware/WARP creation via dynamically loaded `d3d11.dll`.

#![allow(non_snake_case, non_camel_case_types, clippy::too_many_arguments)]

use super::{
    CullMode, FrameScratch, GpuBackend, HwBlend, LowOp, MaskSampling, MeshShaderMode, MipLevel,
    PassTarget, StencilMode, TargetInfo, TriSource, BACKEND_D3D11, FILTER_ANISO_16X,
    FILTER_ANISO_4X, FILTER_ANISO_8X, FILTER_NEAREST, FILTER_TRILINEAR,
};
use std::collections::HashMap;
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

// `IDXGIDevice` {54ec77fa-1377-44e6-8c32-88fd5f44c84c}
const IID_IDXGIDEVICE: GUID = GUID {
    data1: 0x54ec_77fa,
    data2: 0x1377,
    data3: 0x44e6,
    data4: [0x8c, 0x32, 0x88, 0xfd, 0x5f, 0x44, 0xc8, 0x4c],
};

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct LUID {
    LowPart: u32,
    HighPart: i32,
}

#[repr(C)]
struct DXGI_ADAPTER_DESC {
    Description: [u16; 128],
    VendorId: u32,
    DeviceId: u32,
    SubSysId: u32,
    Revision: u32,
    DedicatedVideoMemory: usize,
    DedicatedSystemMemory: usize,
    SharedSystemMemory: usize,
    AdapterLuid: LUID,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct DXGI_SAMPLE_DESC {
    Count: u32,
    Quality: u32,
}

// DXGI_FORMAT values
const DXGI_FORMAT_R32G32B32A32_FLOAT: u32 = 2;
const DXGI_FORMAT_R32G32_FLOAT: u32 = 16;
const DXGI_FORMAT_R32_UINT: u32 = 42;
const DXGI_FORMAT_D24_UNORM_S8_UINT: u32 = 45;
const DXGI_FORMAT_B8G8R8A8_UNORM: u32 = 87;

// D3D11CreateDevice constants
const D3D_DRIVER_TYPE_HARDWARE: u32 = 1;
const D3D_DRIVER_TYPE_WARP: u32 = 5;
const D3D_FEATURE_LEVEL_11_0: u32 = 0xb000;
const D3D_FEATURE_LEVEL_10_1: u32 = 0xa100;
const D3D_FEATURE_LEVEL_10_0: u32 = 0xa000;
const D3D11_SDK_VERSION: u32 = 7;
const D3D11_CREATE_DEVICE_BGRA_SUPPORT: u32 = 0x20;

// D3D11 usage, bind, CPU access, map, clear, and topology constants
const D3D11_USAGE_DEFAULT: u32 = 0;
const D3D11_USAGE_IMMUTABLE: u32 = 1;
const D3D11_USAGE_DYNAMIC: u32 = 2;
const D3D11_USAGE_STAGING: u32 = 3;

const D3D11_BIND_VERTEX_BUFFER: u32 = 0x1;
const D3D11_BIND_INDEX_BUFFER: u32 = 0x2;
const D3D11_BIND_CONSTANT_BUFFER: u32 = 0x4;
const D3D11_BIND_SHADER_RESOURCE: u32 = 0x8;
const D3D11_BIND_RENDER_TARGET: u32 = 0x20;
const D3D11_BIND_DEPTH_STENCIL: u32 = 0x40;

const D3D11_CPU_ACCESS_WRITE: u32 = 0x10000;
const D3D11_CPU_ACCESS_READ: u32 = 0x20000;

const D3D11_MAP_READ: u32 = 1;
const D3D11_MAP_WRITE_DISCARD: u32 = 4;
const D3D11_MAP_WRITE_NO_OVERWRITE: u32 = 5;

const D3D11_SRV_DIMENSION_TEXTURE2D: u32 = 4;
const D3D11_CLEAR_STENCIL: u32 = 0x2;

const D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST: u32 = 4;
const D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP: u32 = 5;

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_BUFFER_DESC {
    ByteWidth: u32,
    Usage: u32,
    BindFlags: u32,
    CPUAccessFlags: u32,
    MiscFlags: u32,
    StructureByteStride: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_TEXTURE2D_DESC {
    Width: u32,
    Height: u32,
    MipLevels: u32,
    ArraySize: u32,
    Format: u32,
    SampleDesc: DXGI_SAMPLE_DESC,
    Usage: u32,
    BindFlags: u32,
    CPUAccessFlags: u32,
    MiscFlags: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_SUBRESOURCE_DATA {
    pSysMem: *const c_void,
    SysMemPitch: u32,
    SysMemSlicePitch: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_MAPPED_SUBRESOURCE {
    pData: *mut c_void,
    RowPitch: u32,
    DepthPitch: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_INPUT_ELEMENT_DESC {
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
struct D3D11_RENDER_TARGET_BLEND_DESC {
    BlendEnable: BOOL,
    SrcBlend: u32,
    DestBlend: u32,
    BlendOp: u32,
    SrcBlendAlpha: u32,
    DestBlendAlpha: u32,
    BlendOpAlpha: u32,
    RenderTargetWriteMask: u8,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_BLEND_DESC {
    AlphaToCoverageEnable: BOOL,
    IndependentBlendEnable: BOOL,
    RenderTarget: [D3D11_RENDER_TARGET_BLEND_DESC; 8],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_RASTERIZER_DESC {
    FillMode: u32,
    CullMode: u32,
    FrontCounterClockwise: BOOL,
    DepthBias: i32,
    DepthBiasClamp: f32,
    SlopeScaledDepthBias: f32,
    DepthClipEnable: BOOL,
    ScissorEnable: BOOL,
    MultisampleEnable: BOOL,
    AntialiasedLineEnable: BOOL,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_DEPTH_STENCILOP_DESC {
    StencilFailOp: u32,
    StencilDepthFailOp: u32,
    StencilPassOp: u32,
    StencilFunc: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_DEPTH_STENCIL_DESC {
    DepthEnable: BOOL,
    DepthWriteMask: u32,
    DepthFunc: u32,
    StencilEnable: BOOL,
    StencilReadMask: u8,
    StencilWriteMask: u8,
    FrontFace: D3D11_DEPTH_STENCILOP_DESC,
    BackFace: D3D11_DEPTH_STENCILOP_DESC,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_SAMPLER_DESC {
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
struct D3D11_SHADER_RESOURCE_VIEW_DESC {
    Format: u32,
    ViewDimension: u32,
    u: [u32; 4], // D3D11_TEX2D_SRV uses u[0] = MostDetailedMip, u[1] = MipLevels
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_VIEWPORT {
    TopLeftX: f32,
    TopLeftY: f32,
    Width: f32,
    Height: f32,
    MinDepth: f32,
    MaxDepth: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_RECT {
    left: i32,
    top: i32,
    right: i32,
    bottom: i32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct D3D11_BOX {
    left: u32,
    top: u32,
    front: u32,
    right: u32,
    bottom: u32,
    back: u32,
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

const CB_BYTE_WIDTH: u32 = 256;

const _: () = {
    assert!(std::mem::size_of::<MeshUniforms>() == 144);
    assert!(std::mem::size_of::<MeshUniforms>() <= CB_BYTE_WIDTH as usize);
    assert!(std::mem::size_of::<CompositeUniforms>() == 48);
    assert!(std::mem::size_of::<LineUniforms>() == 48);
    assert!(std::mem::size_of::<PointUniforms>() == 80);
    assert!(std::mem::size_of::<DownsampleUniforms>() == 16);
};

#[cfg(not(p2l_precompiled_d3d12_shaders))]
const HLSL_SOURCE: &str = include_str!("p2l_d3d12.hlsl");

#[link(name = "kernel32", kind = "dylib")]
extern "system" {
    fn LoadLibraryA(lpLibFileName: *const c_char) -> *mut c_void;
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

#[cfg(not(p2l_precompiled_d3d12_shaders))]
unsafe fn blob_bytes(blob: *mut c_void) -> (*const c_void, usize) {
    let ptr_f: unsafe extern "system" fn(*mut c_void) -> *mut c_void =
        std::mem::transmute(vtable_slot(blob, 3));
    let len_f: unsafe extern "system" fn(*mut c_void) -> usize =
        std::mem::transmute(vtable_slot(blob, 4));
    (ptr_f(blob) as *const c_void, len_f(blob))
}

unsafe fn create_standalone_d3d11_device() -> Result<(*mut c_void, *mut c_void), String> {
    let dll = LoadLibraryA(c"d3d11.dll".as_ptr());
    if dll.is_null() {
        return Err("d3d11.dll unavailable on this Windows system".to_string());
    }
    let proc = GetProcAddress(dll, c"D3D11CreateDevice".as_ptr());
    if proc.is_null() {
        return Err("D3D11CreateDevice entry point missing in d3d11.dll".to_string());
    }
    let create_fn: D3D11CreateDeviceFn = std::mem::transmute(proc);
    let levels = [
        D3D_FEATURE_LEVEL_11_0,
        D3D_FEATURE_LEVEL_10_1,
        D3D_FEATURE_LEVEL_10_0,
    ];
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
        "D3D11CreateDevice failed for both hardware and WARP: HRESULT 0x{:08x}",
        last_hr as u32
    ))
}

struct D3d11TextureEntry {
    tex: *mut c_void,
    srv: *mut c_void,
    width: u32,
    height: u32,
    mipmapped: bool,
    filtering: i32,
}

impl Drop for D3d11TextureEntry {
    fn drop(&mut self) {
        unsafe {
            com_release(self.srv);
            com_release(self.tex);
        }
    }
}

struct DynamicBuf {
    buf: *mut c_void,
    cap: u32,
    used: u32,
    bind_flags: u32,
}

impl DynamicBuf {
    fn new(bind_flags: u32) -> Self {
        Self {
            buf: ptr::null_mut(),
            cap: 0,
            used: 0,
            bind_flags,
        }
    }

    fn release(&mut self) {
        unsafe { com_release(self.buf) };
        self.buf = ptr::null_mut();
        self.cap = 0;
        self.used = 0;
    }
}

impl Drop for DynamicBuf {
    fn drop(&mut self) {
        self.release();
    }
}

struct D3d11Mesh {
    pos_buf: *mut c_void,
    pos_cap: u32,
    uv_buf: *mut c_void,
    uv_cap: u32,
    idx_buf: *mut c_void,
    idx_cap: u32,
    idx_count: u32,
}

impl Default for D3d11Mesh {
    fn default() -> Self {
        Self {
            pos_buf: ptr::null_mut(),
            pos_cap: 0,
            uv_buf: ptr::null_mut(),
            uv_cap: 0,
            idx_buf: ptr::null_mut(),
            idx_cap: 0,
            idx_count: 0,
        }
    }
}

impl Drop for D3d11Mesh {
    fn drop(&mut self) {
        unsafe {
            com_release(self.pos_buf);
            com_release(self.uv_buf);
            com_release(self.idx_buf);
        }
    }
}

struct D3d11Offscreen {
    color_tex: *mut c_void,
    rtv: *mut c_void,
    srv: *mut c_void,
    ds_tex: *mut c_void,
    dsv: *mut c_void,
    width: u32,
    height: u32,
}

impl D3d11Offscreen {
    fn release(&mut self) {
        unsafe {
            com_release(self.dsv);
            com_release(self.ds_tex);
            com_release(self.srv);
            com_release(self.rtv);
            com_release(self.color_tex);
        }
        self.dsv = ptr::null_mut();
        self.ds_tex = ptr::null_mut();
        self.srv = ptr::null_mut();
        self.rtv = ptr::null_mut();
        self.color_tex = ptr::null_mut();
        self.width = 0;
        self.height = 0;
    }
}

impl Drop for D3d11Offscreen {
    fn drop(&mut self) {
        self.release();
    }
}

pub struct D3d11Target {
    capacity_width: u32,
    capacity_height: u32,
    effective_samples: u32,
    effective_scale: u32,
    resolve_tex: *mut c_void,
    resolve_rtv: *mut c_void,
    msaa_tex: *mut c_void,
    msaa_rtv: *mut c_void,
    ssaa_tex: *mut c_void,
    ssaa_rtv: *mut c_void,
    ssaa_srv: *mut c_void,
    ds_tex: *mut c_void,
    dsv: *mut c_void,
    staging_tex: *mut c_void,
    staging_w: u32,
    staging_h: u32,
}

impl D3d11Target {
    fn release_all(&mut self) {
        unsafe {
            com_release(self.staging_tex);
            com_release(self.dsv);
            com_release(self.ds_tex);
            com_release(self.ssaa_srv);
            com_release(self.ssaa_rtv);
            com_release(self.ssaa_tex);
            com_release(self.msaa_rtv);
            com_release(self.msaa_tex);
            com_release(self.resolve_rtv);
            com_release(self.resolve_tex);
        }
        self.staging_tex = ptr::null_mut();
        self.staging_w = 0;
        self.staging_h = 0;
        self.dsv = ptr::null_mut();
        self.ds_tex = ptr::null_mut();
        self.ssaa_srv = ptr::null_mut();
        self.ssaa_rtv = ptr::null_mut();
        self.ssaa_tex = ptr::null_mut();
        self.msaa_rtv = ptr::null_mut();
        self.msaa_tex = ptr::null_mut();
        self.resolve_rtv = ptr::null_mut();
        self.resolve_tex = ptr::null_mut();
        self.capacity_width = 0;
        self.capacity_height = 0;
        self.effective_samples = 1;
        self.effective_scale = 1;
    }
}

impl Drop for D3d11Target {
    fn drop(&mut self) {
        self.release_all();
    }
}

pub struct D3d11Backend {
    device: *mut c_void,
    context: *mut c_void,
    adapter_name: CString,
    // Shaders & input layouts
    vs_mesh: *mut c_void,
    ps_mesh: *mut c_void,
    vs_full: *mut c_void,
    ps_comp: *mut c_void,
    vs_line: *mut c_void,
    ps_line: *mut c_void,
    vs_point: *mut c_void,
    ps_point: *mut c_void,
    ps_down: *mut c_void,
    il_mesh: *mut c_void,
    il_line: *mut c_void,
    il_point: *mut c_void,
    // Fixed pipeline state objects
    // blend_states[blend_mode: 0..4][color_write: 0..2]
    blend_states: [[*mut c_void; 2]; 4],
    // rs_states[cull: 0..3][msaa: 0..2]
    rs_states: [[*mut c_void; 2]; 3],
    // ds_states[stencil_code: 0..6]
    ds_states: [*mut c_void; 6],
    // samplers: 0=nearest, 1=bilinear, 2=trilinear(also s1), 3=aniso4, 4=aniso8, 5=aniso16
    samplers: [*mut c_void; 6],
    // Shared uniform buffer & static clear-rect triangle VB
    cb0: *mut c_void,
    clear_tri_vb: *mut c_void,
    // Reusable dynamic inline buffers
    inline_pos_vb: DynamicBuf,
    inline_uv_vb: DynamicBuf,
    inline_idx_ib: DynamicBuf,
    inline_inst_vb: DynamicBuf,
    // Dummy 1x1 transparent BGRA8 texture for unused SRV slots
    dummy_tex: *mut c_void,
    dummy_srv: *mut c_void,
    // User resources
    next_tex_id: u32,
    textures: HashMap<u32, D3d11TextureEntry>,
    meshes: HashMap<u32, D3d11Mesh>,
    // Offscreen passes & snapshot copy target
    layers: Vec<D3d11Offscreen>,
    mask_offscreen: Option<D3d11Offscreen>,
    snapshot_tex: *mut c_void,
    snapshot_srv: *mut c_void,
    snapshot_w: u32,
    snapshot_h: u32,
}

impl Drop for D3d11Backend {
    fn drop(&mut self) {
        unsafe {
            if !self.context.is_null() {
                let nulls_srv = [ptr::null_mut(); 3];
                let ps_srvs: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
                    std::mem::transmute(vtable_slot(self.context, 8));
                ps_srvs(self.context, 0, 3, nulls_srv.as_ptr());
                let om_rt: unsafe extern "system" fn(*mut c_void, u32, *const *mut c_void, *mut c_void) =
                    std::mem::transmute(vtable_slot(self.context, 33));
                om_rt(self.context, 0, ptr::null(), ptr::null_mut());
            }
            self.textures.clear();
            self.meshes.clear();
            self.layers.clear();
            self.mask_offscreen = None;
            com_release(self.snapshot_srv);
            com_release(self.snapshot_tex);
            com_release(self.dummy_srv);
            com_release(self.dummy_tex);
            self.inline_pos_vb.release();
            self.inline_uv_vb.release();
            self.inline_idx_ib.release();
            self.inline_inst_vb.release();
            com_release(self.clear_tri_vb);
            com_release(self.cb0);
            for s in &mut self.samplers {
                com_release(*s);
                *s = ptr::null_mut();
            }
            for d in &mut self.ds_states {
                com_release(*d);
                *d = ptr::null_mut();
            }
            for row in &mut self.rs_states {
                for r in row {
                    com_release(*r);
                    *r = ptr::null_mut();
                }
            }
            for row in &mut self.blend_states {
                for b in row {
                    com_release(*b);
                    *b = ptr::null_mut();
                }
            }
            com_release(self.il_point);
            com_release(self.il_line);
            com_release(self.il_mesh);
            com_release(self.ps_down);
            com_release(self.ps_point);
            com_release(self.vs_point);
            com_release(self.ps_line);
            com_release(self.vs_line);
            com_release(self.ps_comp);
            com_release(self.vs_full);
            com_release(self.ps_mesh);
            com_release(self.vs_mesh);
            com_release(self.context);
            com_release(self.device);
        }
    }
}

impl D3d11Backend {
    pub fn new(d3d11_device: u64, d3d11_context: u64) -> Result<Self, String> {
        unsafe {
            let (device, context) = if d3d11_device != 0 && d3d11_context != 0 {
                let d = d3d11_device as *mut c_void;
                let c = d3d11_context as *mut c_void;
                com_add_ref(d);
                com_add_ref(c);
                (d, c)
            } else if d3d11_device != 0 && d3d11_context == 0 {
                let d = d3d11_device as *mut c_void;
                com_add_ref(d);
                let get_imm: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) =
                    std::mem::transmute(vtable_slot(d, 40));
                let mut c: *mut c_void = ptr::null_mut();
                get_imm(d, &mut c);
                if c.is_null() {
                    com_release(d);
                    return Err("ID3D11Device::GetImmediateContext returned null".to_string());
                }
                (d, c)
            } else if d3d11_device == 0 && d3d11_context == 0 {
                create_standalone_d3d11_device()?
            } else {
                return Err(
                    "Direct3D 11 device pointer is null while context pointer is non-null"
                        .to_string(),
                );
            };

            let adapter_name = Self::query_adapter_name(device);

            let mut backend = Self {
                device,
                context,
                adapter_name,
                vs_mesh: ptr::null_mut(),
                ps_mesh: ptr::null_mut(),
                vs_full: ptr::null_mut(),
                ps_comp: ptr::null_mut(),
                vs_line: ptr::null_mut(),
                ps_line: ptr::null_mut(),
                vs_point: ptr::null_mut(),
                ps_point: ptr::null_mut(),
                ps_down: ptr::null_mut(),
                il_mesh: ptr::null_mut(),
                il_line: ptr::null_mut(),
                il_point: ptr::null_mut(),
                blend_states: [[ptr::null_mut(); 2]; 4],
                rs_states: [[ptr::null_mut(); 2]; 3],
                ds_states: [ptr::null_mut(); 6],
                samplers: [ptr::null_mut(); 6],
                cb0: ptr::null_mut(),
                clear_tri_vb: ptr::null_mut(),
                inline_pos_vb: DynamicBuf::new(D3D11_BIND_VERTEX_BUFFER),
                inline_uv_vb: DynamicBuf::new(D3D11_BIND_VERTEX_BUFFER),
                inline_idx_ib: DynamicBuf::new(D3D11_BIND_INDEX_BUFFER),
                inline_inst_vb: DynamicBuf::new(D3D11_BIND_VERTEX_BUFFER),
                dummy_tex: ptr::null_mut(),
                dummy_srv: ptr::null_mut(),
                next_tex_id: 1,
                textures: HashMap::new(),
                meshes: HashMap::new(),
                layers: Vec::new(),
                mask_offscreen: None,
                snapshot_tex: ptr::null_mut(),
                snapshot_srv: ptr::null_mut(),
                snapshot_w: 0,
                snapshot_h: 0,
            };

            backend.init_resources()?;

            let removed = backend.device_removed_reason();
            if removed != 0 {
                return Err(format!(
                    "D3D11 device removed during initialization: HRESULT 0x{:08x}",
                    removed as u32
                ));
            }
            Ok(backend)
        }
    }

    unsafe fn init_resources(&mut self) -> Result<(), String> {
        #[cfg(p2l_precompiled_d3d12_shaders)]
        let (
            vs_mesh_bc,
            ps_mesh_bc,
            vs_full_bc,
            ps_comp_bc,
            vs_line_bc,
            ps_line_bc,
            vs_point_bc,
            ps_point_bc,
            ps_down_bc,
        ): (&[u8], &[u8], &[u8], &[u8], &[u8], &[u8], &[u8], &[u8], &[u8]) = (
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_mesh_vs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_mesh_fs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_fullscreen_vs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_composite_fs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_line_vs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_line_fs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_point_vs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_point_fs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_downsample_fs.dxbc")),
        );

        #[cfg(not(p2l_precompiled_d3d12_shaders))]
        let (
            vs_mesh_v,
            ps_mesh_v,
            vs_full_v,
            ps_comp_v,
            vs_line_v,
            ps_line_v,
            vs_point_v,
            ps_point_v,
            ps_down_v,
        ) = {
            let d3dc = LoadLibraryA(c"d3dcompiler_47.dll".as_ptr());
            if d3dc.is_null() {
                return Err("d3dcompiler_47.dll unavailable on this Windows system".to_string());
            }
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
                        let s = String::from_utf8_lossy(std::slice::from_raw_parts(
                            p as *const u8,
                            n,
                        ))
                        .into_owned();
                        com_release(err_blob);
                        s
                    } else {
                        format!("HRESULT 0x{:08x}", hr as u32)
                    };
                    return Err(format!("HLSL compile failed ({entry:?}): {msg}"));
                }
                if !err_blob.is_null() {
                    com_release(err_blob);
                }
                let (p, n) = blob_bytes(code_blob);
                let vec = std::slice::from_raw_parts(p as *const u8, n).to_vec();
                com_release(code_blob);
                Ok(vec)
            };
            (
                compile_hlsl(c"p2l_mesh_vs", c"vs_5_0")?,
                compile_hlsl(c"p2l_mesh_fs", c"ps_5_0")?,
                compile_hlsl(c"p2l_fullscreen_vs", c"vs_5_0")?,
                compile_hlsl(c"p2l_composite_fs", c"ps_5_0")?,
                compile_hlsl(c"p2l_line_vs", c"vs_5_0")?,
                compile_hlsl(c"p2l_line_fs", c"ps_5_0")?,
                compile_hlsl(c"p2l_point_vs", c"vs_5_0")?,
                compile_hlsl(c"p2l_point_fs", c"ps_5_0")?,
                compile_hlsl(c"p2l_downsample_fs", c"ps_5_0")?,
            )
        };
        #[cfg(not(p2l_precompiled_d3d12_shaders))]
        let (
            vs_mesh_bc,
            ps_mesh_bc,
            vs_full_bc,
            ps_comp_bc,
            vs_line_bc,
            ps_line_bc,
            vs_point_bc,
            ps_point_bc,
            ps_down_bc,
        ) = (
            vs_mesh_v.as_slice(),
            ps_mesh_v.as_slice(),
            vs_full_v.as_slice(),
            ps_comp_v.as_slice(),
            vs_line_v.as_slice(),
            ps_line_v.as_slice(),
            vs_point_v.as_slice(),
            ps_point_v.as_slice(),
            ps_down_v.as_slice(),
        );

        let create_vs: unsafe extern "system" fn(
            *mut c_void,
            *const c_void,
            usize,
            *mut c_void,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 12));
        let create_ps: unsafe extern "system" fn(
            *mut c_void,
            *const c_void,
            usize,
            *mut c_void,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 15));
        let create_il: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_INPUT_ELEMENT_DESC,
            u32,
            *const c_void,
            usize,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 11));

        let make_vs = |bc: &[u8], name: &str| -> Result<*mut c_void, String> {
            let mut out: *mut c_void = ptr::null_mut();
            let hr = create_vs(
                self.device,
                bc.as_ptr() as *const c_void,
                bc.len(),
                ptr::null_mut(),
                &mut out,
            );
            if hr < 0 || out.is_null() {
                Err(format!("CreateVertexShader({name}) failed: 0x{:08x}", hr as u32))
            } else {
                Ok(out)
            }
        };
        let make_ps = |bc: &[u8], name: &str| -> Result<*mut c_void, String> {
            let mut out: *mut c_void = ptr::null_mut();
            let hr = create_ps(
                self.device,
                bc.as_ptr() as *const c_void,
                bc.len(),
                ptr::null_mut(),
                &mut out,
            );
            if hr < 0 || out.is_null() {
                Err(format!("CreatePixelShader({name}) failed: 0x{:08x}", hr as u32))
            } else {
                Ok(out)
            }
        };

        self.vs_mesh = make_vs(vs_mesh_bc, "p2l_mesh_vs")?;
        self.ps_mesh = make_ps(ps_mesh_bc, "p2l_mesh_fs")?;
        self.vs_full = make_vs(vs_full_bc, "p2l_fullscreen_vs")?;
        self.ps_comp = make_ps(ps_comp_bc, "p2l_composite_fs")?;
        self.vs_line = make_vs(vs_line_bc, "p2l_line_vs")?;
        self.ps_line = make_ps(ps_line_bc, "p2l_line_fs")?;
        self.vs_point = make_vs(vs_point_bc, "p2l_point_vs")?;
        self.ps_point = make_ps(ps_point_bc, "p2l_point_fs")?;
        self.ps_down = make_ps(ps_down_bc, "p2l_downsample_fs")?;

        // Input layouts
        let mesh_elems = [
            D3D11_INPUT_ELEMENT_DESC {
                SemanticName: c"POSITION".as_ptr(),
                SemanticIndex: 0,
                Format: DXGI_FORMAT_R32G32_FLOAT,
                InputSlot: 0,
                AlignedByteOffset: 0,
                InputSlotClass: 0, // PER_VERTEX_DATA
                InstanceDataStepRate: 0,
            },
            D3D11_INPUT_ELEMENT_DESC {
                SemanticName: c"TEXCOORD".as_ptr(),
                SemanticIndex: 0,
                Format: DXGI_FORMAT_R32G32_FLOAT,
                InputSlot: 1,
                AlignedByteOffset: 0,
                InputSlotClass: 0,
                InstanceDataStepRate: 0,
            },
        ];
        let hr = create_il(
            self.device,
            mesh_elems.as_ptr(),
            mesh_elems.len() as u32,
            vs_mesh_bc.as_ptr() as *const c_void,
            vs_mesh_bc.len(),
            &mut self.il_mesh,
        );
        if hr < 0 || self.il_mesh.is_null() {
            return Err(format!("CreateInputLayout(mesh) failed: 0x{:08x}", hr as u32));
        }

        let line_elems = [D3D11_INPUT_ELEMENT_DESC {
            SemanticName: c"TEXCOORD".as_ptr(),
            SemanticIndex: 0,
            Format: DXGI_FORMAT_R32G32B32A32_FLOAT,
            InputSlot: 0,
            AlignedByteOffset: 0,
            InputSlotClass: 1, // PER_INSTANCE_DATA
            InstanceDataStepRate: 1,
        }];
        let hr = create_il(
            self.device,
            line_elems.as_ptr(),
            line_elems.len() as u32,
            vs_line_bc.as_ptr() as *const c_void,
            vs_line_bc.len(),
            &mut self.il_line,
        );
        if hr < 0 || self.il_line.is_null() {
            return Err(format!("CreateInputLayout(line) failed: 0x{:08x}", hr as u32));
        }

        let point_elems = [D3D11_INPUT_ELEMENT_DESC {
            SemanticName: c"TEXCOORD".as_ptr(),
            SemanticIndex: 0,
            Format: DXGI_FORMAT_R32G32_FLOAT,
            InputSlot: 0,
            AlignedByteOffset: 0,
            InputSlotClass: 1, // PER_INSTANCE_DATA
            InstanceDataStepRate: 1,
        }];
        let hr = create_il(
            self.device,
            point_elems.as_ptr(),
            point_elems.len() as u32,
            vs_point_bc.as_ptr() as *const c_void,
            vs_point_bc.len(),
            &mut self.il_point,
        );
        if hr < 0 || self.il_point.is_null() {
            return Err(format!("CreateInputLayout(point) failed: 0x{:08x}", hr as u32));
        }

        // Blend states: 4 modes x 2 color_write masks
        // D3D11_BLEND: ZERO=1, ONE=2, INV_SRC_ALPHA=6, DEST_COLOR=9; OP_ADD=1
        let create_bs: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_BLEND_DESC,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 20));
        let empty_rt = D3D11_RENDER_TARGET_BLEND_DESC {
            BlendEnable: 0,
            SrcBlend: 2,
            DestBlend: 1,
            BlendOp: 1,
            SrcBlendAlpha: 2,
            DestBlendAlpha: 1,
            BlendOpAlpha: 1,
            RenderTargetWriteMask: 0x0f,
        };
        for blend in 0..4usize {
            for cw in 0..2usize {
                let write_mask = if cw == 1 { 0x0f } else { 0x00 };
                let rt0 = match blend {
                    0 => D3D11_RENDER_TARGET_BLEND_DESC {
                        BlendEnable: 0,
                        SrcBlend: 2,
                        DestBlend: 1,
                        BlendOp: 1,
                        SrcBlendAlpha: 2,
                        DestBlendAlpha: 1,
                        BlendOpAlpha: 1,
                        RenderTargetWriteMask: write_mask,
                    },
                    1 => D3D11_RENDER_TARGET_BLEND_DESC {
                        BlendEnable: 1,
                        SrcBlend: 2,      // ONE
                        DestBlend: 6,     // INV_SRC_ALPHA
                        BlendOp: 1,       // ADD
                        SrcBlendAlpha: 2, // ONE
                        DestBlendAlpha: 6,
                        BlendOpAlpha: 1,
                        RenderTargetWriteMask: write_mask,
                    },
                    2 => D3D11_RENDER_TARGET_BLEND_DESC {
                        BlendEnable: 1,
                        SrcBlend: 2,      // ONE
                        DestBlend: 2,     // ONE
                        BlendOp: 1,       // ADD
                        SrcBlendAlpha: 1, // ZERO
                        DestBlendAlpha: 2, // ONE
                        BlendOpAlpha: 1,
                        RenderTargetWriteMask: write_mask,
                    },
                    _ => D3D11_RENDER_TARGET_BLEND_DESC {
                        BlendEnable: 1,
                        SrcBlend: 9,      // DEST_COLOR
                        DestBlend: 6,     // INV_SRC_ALPHA
                        BlendOp: 1,       // ADD
                        SrcBlendAlpha: 1, // ZERO
                        DestBlendAlpha: 2, // ONE
                        BlendOpAlpha: 1,
                        RenderTargetWriteMask: write_mask,
                    },
                };
                let bd = D3D11_BLEND_DESC {
                    AlphaToCoverageEnable: 0,
                    IndependentBlendEnable: 0,
                    RenderTarget: [
                        rt0, empty_rt, empty_rt, empty_rt, empty_rt, empty_rt, empty_rt, empty_rt,
                    ],
                };
                let hr = create_bs(self.device, &bd, &mut self.blend_states[blend][cw]);
                if hr < 0 || self.blend_states[blend][cw].is_null() {
                    return Err(format!("CreateBlendState failed: 0x{:08x}", hr as u32));
                }
            }
        }

        // Rasterizer states: 3 cull modes x 2 msaa flags
        let create_rs: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_RASTERIZER_DESC,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 22));
        for cull in 0..3usize {
            for msaa in 0..2usize {
                let rd = D3D11_RASTERIZER_DESC {
                    FillMode: 3, // SOLID
                    CullMode: match cull {
                        1 => 3, // BACK
                        2 => 2, // FRONT
                        _ => 1, // NONE
                    },
                    FrontCounterClockwise: 1,
                    DepthBias: 0,
                    DepthBiasClamp: 0.0,
                    SlopeScaledDepthBias: 0.0,
                    DepthClipEnable: 1,
                    ScissorEnable: 1,
                    MultisampleEnable: msaa as BOOL,
                    AntialiasedLineEnable: 0,
                };
                let hr = create_rs(self.device, &rd, &mut self.rs_states[cull][msaa]);
                if hr < 0 || self.rs_states[cull][msaa].is_null() {
                    return Err(format!("CreateRasterizerState failed: 0x{:08x}", hr as u32));
                }
            }
        }

        // Depth-stencil states: 0=disabled, 1=write1, 2=test1, 3=invert_eo, 4=cover_eo, 5=once
        // STENCIL_OP: KEEP=1, ZERO=2, REPLACE=3, INCR_SAT=4, INVERT=6
        // COMPARISON: EQUAL=3, NOT_EQUAL=6, ALWAYS=8
        let create_ds: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_DEPTH_STENCIL_DESC,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 21));
        for st in 0..6usize {
            let (st_enable, write_mask, op) = match st {
                0 => (
                    0,
                    0xff,
                    D3D11_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 1,
                        StencilFunc: 8,
                    },
                ),
                1 => (
                    1,
                    0xff,
                    D3D11_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 3, // REPLACE
                        StencilFunc: 8,   // ALWAYS
                    },
                ),
                2 => (
                    1,
                    0x00,
                    D3D11_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 1, // KEEP
                        StencilFunc: 3,   // EQUAL
                    },
                ),
                3 => (
                    1,
                    0xff,
                    D3D11_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 6, // INVERT
                        StencilFunc: 8,   // ALWAYS
                    },
                ),
                4 => (
                    1,
                    0xff,
                    D3D11_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 2, // ZERO
                        StencilDepthFailOp: 2,
                        StencilPassOp: 2, // ZERO
                        StencilFunc: 6,   // NOT_EQUAL
                    },
                ),
                _ => (
                    1,
                    0xff,
                    D3D11_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 4, // INCR_SAT
                        StencilFunc: 3,   // EQUAL
                    },
                ),
            };
            let dsd = D3D11_DEPTH_STENCIL_DESC {
                DepthEnable: 0,
                DepthWriteMask: 0,
                DepthFunc: 8,
                StencilEnable: st_enable,
                StencilReadMask: 0xff,
                StencilWriteMask: write_mask,
                FrontFace: op,
                BackFace: op,
            };
            let hr = create_ds(self.device, &dsd, &mut self.ds_states[st]);
            if hr < 0 || self.ds_states[st].is_null() {
                return Err(format!("CreateDepthStencilState({st}) failed: 0x{:08x}", hr as u32));
            }
        }

        // 6 Sampler states (matching d3d12.rs)
        let create_samp: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_SAMPLER_DESC,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 23));
        let sampler_cfgs: [(u32, f32, u32); 6] = [
            (0x00, 0.0, 1),          // MIN_MAG_MIP_POINT, max_lod 0
            (0x14, 0.0, 1),          // MIN_MAG_LINEAR_MIP_POINT, max_lod 0
            (0x15, 3.402823e38, 1),  // MIN_MAG_MIP_LINEAR
            (0x55, 3.402823e38, 4),  // ANISOTROPIC 4x
            (0x55, 3.402823e38, 8),  // ANISOTROPIC 8x
            (0x55, 3.402823e38, 16), // ANISOTROPIC 16x
        ];
        for (i, &(filter, max_lod, aniso)) in sampler_cfgs.iter().enumerate() {
            let sd = D3D11_SAMPLER_DESC {
                Filter: filter,
                AddressU: 3, // CLAMP
                AddressV: 3,
                AddressW: 3,
                MipLODBias: 0.0,
                MaxAnisotropy: aniso,
                ComparisonFunc: 1, // NEVER
                BorderColor: [0.0; 4],
                MinLOD: 0.0,
                MaxLOD: max_lod,
            };
            let hr = create_samp(self.device, &sd, &mut self.samplers[i]);
            if hr < 0 || self.samplers[i].is_null() {
                return Err(format!("CreateSamplerState({i}) failed: 0x{:08x}", hr as u32));
            }
        }

        // Dynamic constant buffer (256 bytes, multiple of 16)
        self.cb0 = self
            .create_buffer(
                CB_BYTE_WIDTH,
                D3D11_USAGE_DYNAMIC,
                D3D11_BIND_CONSTANT_BUFFER,
                D3D11_CPU_ACCESS_WRITE,
                None,
            )
            .ok_or_else(|| "CreateBuffer(cb0) failed".to_string())?;

        // Static fullscreen triangle VB for scissored sub-rect RTV clears
        let clear_verts: [f32; 6] = [0.0, 0.0, 2.0, 0.0, 0.0, 2.0];
        self.clear_tri_vb = self
            .create_buffer(
                std::mem::size_of_val(&clear_verts) as u32,
                D3D11_USAGE_IMMUTABLE,
                D3D11_BIND_VERTEX_BUFFER,
                0,
                Some(clear_verts.as_ptr() as *const c_void),
            )
            .ok_or_else(|| "CreateBuffer(clear_tri_vb) failed".to_string())?;

        // Dummy 1x1 transparent BGRA8 texture & SRV
        let zero_px = [0u8; 4];
        let init = D3D11_SUBRESOURCE_DATA {
            pSysMem: zero_px.as_ptr() as *const c_void,
            SysMemPitch: 4,
            SysMemSlicePitch: 0,
        };
        let dummy_desc = D3D11_TEXTURE2D_DESC {
            Width: 1,
            Height: 1,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_IMMUTABLE,
            BindFlags: D3D11_BIND_SHADER_RESOURCE,
            CPUAccessFlags: 0,
            MiscFlags: 0,
        };
        self.dummy_tex = self
            .create_tex2d(&dummy_desc, Some(&init))
            .ok_or_else(|| "CreateTexture2D(dummy) failed".to_string())?;
        self.dummy_srv = self
            .create_srv_2d(self.dummy_tex, DXGI_FORMAT_B8G8R8A8_UNORM, 1)
            .ok_or_else(|| "CreateShaderResourceView(dummy) failed".to_string())?;

        Ok(())
    }

    unsafe fn query_adapter_name(device: *mut c_void) -> CString {
        let qi: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(device, 0));
        let mut dxgi_dev: *mut c_void = ptr::null_mut();
        if qi(device, &IID_IDXGIDEVICE, &mut dxgi_dev) >= 0 && !dxgi_dev.is_null() {
            // IDXGIDevice::GetAdapter is vtable slot 7.
            let get_adapter: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) -> HRESULT =
                std::mem::transmute(vtable_slot(dxgi_dev, 7));
            let mut adapter: *mut c_void = ptr::null_mut();
            if get_adapter(dxgi_dev, &mut adapter) >= 0 && !adapter.is_null() {
                // IDXGIAdapter::GetDesc is vtable slot 8.
                let get_desc: unsafe extern "system" fn(
                    *mut c_void,
                    *mut DXGI_ADAPTER_DESC,
                ) -> HRESULT = std::mem::transmute(vtable_slot(adapter, 8));
                let mut desc: DXGI_ADAPTER_DESC = std::mem::zeroed();
                if get_desc(adapter, &mut desc) >= 0 {
                    let len = desc
                        .Description
                        .iter()
                        .position(|&c| c == 0)
                        .unwrap_or(desc.Description.len());
                    let name = String::from_utf16_lossy(&desc.Description[..len])
                        .trim()
                        .replace('\0', "");
                    com_release(adapter);
                    com_release(dxgi_dev);
                    if !name.is_empty() {
                        return CString::new(name).unwrap();
                    }
                    return CString::new("Direct3D 11 GPU").unwrap();
                }
                com_release(adapter);
            }
            com_release(dxgi_dev);
        }
        CString::new("Direct3D 11 GPU").unwrap()
    }

    #[inline]
    unsafe fn device_removed_reason(&self) -> HRESULT {
        let f: unsafe extern "system" fn(*mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(self.device, 39));
        f(self.device)
    }

    #[inline]
    unsafe fn is_device_removed(&self) -> bool {
        self.device_removed_reason() != 0
    }

    unsafe fn create_buffer(
        &self,
        byte_width: u32,
        usage: u32,
        bind_flags: u32,
        cpu_access: u32,
        init_ptr: Option<*const c_void>,
    ) -> Option<*mut c_void> {
        let desc = D3D11_BUFFER_DESC {
            ByteWidth: byte_width.max(16),
            Usage: usage,
            BindFlags: bind_flags,
            CPUAccessFlags: cpu_access,
            MiscFlags: 0,
            StructureByteStride: 0,
        };
        let init_data = init_ptr.map(|p| D3D11_SUBRESOURCE_DATA {
            pSysMem: p,
            SysMemPitch: 0,
            SysMemSlicePitch: 0,
        });
        let create_buf: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_BUFFER_DESC,
            *const D3D11_SUBRESOURCE_DATA,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 3));
        let mut out: *mut c_void = ptr::null_mut();
        let hr = create_buf(
            self.device,
            &desc,
            init_data.as_ref().map_or(ptr::null(), |d| d as *const _),
            &mut out,
        );
        if hr >= 0 && !out.is_null() {
            Some(out)
        } else {
            None
        }
    }

    unsafe fn create_tex2d(
        &self,
        desc: &D3D11_TEXTURE2D_DESC,
        init_data: Option<*const D3D11_SUBRESOURCE_DATA>,
    ) -> Option<*mut c_void> {
        let create_t: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_TEXTURE2D_DESC,
            *const D3D11_SUBRESOURCE_DATA,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 5));
        let mut out: *mut c_void = ptr::null_mut();
        let hr = create_t(
            self.device,
            desc,
            init_data.unwrap_or(ptr::null()),
            &mut out,
        );
        if hr >= 0 && !out.is_null() {
            Some(out)
        } else {
            None
        }
    }

    unsafe fn create_srv_2d(
        &self,
        res: *mut c_void,
        format: u32,
        mip_levels: u32,
    ) -> Option<*mut c_void> {
        let desc = D3D11_SHADER_RESOURCE_VIEW_DESC {
            Format: format,
            ViewDimension: D3D11_SRV_DIMENSION_TEXTURE2D,
            u: [0, mip_levels.max(1), 0, 0],
        };
        let create_srv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const D3D11_SHADER_RESOURCE_VIEW_DESC,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 7));
        let mut out: *mut c_void = ptr::null_mut();
        let hr = create_srv(self.device, res, &desc, &mut out);
        if hr >= 0 && !out.is_null() {
            Some(out)
        } else {
            None
        }
    }

    unsafe fn create_rtv(&self, res: *mut c_void) -> Option<*mut c_void> {
        let create_rtv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const c_void,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 9));
        let mut out: *mut c_void = ptr::null_mut();
        let hr = create_rtv(self.device, res, ptr::null(), &mut out);
        if hr >= 0 && !out.is_null() {
            Some(out)
        } else {
            None
        }
    }

    unsafe fn create_dsv(&self, res: *mut c_void) -> Option<*mut c_void> {
        let create_dsv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const c_void,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 10));
        let mut out: *mut c_void = ptr::null_mut();
        let hr = create_dsv(self.device, res, ptr::null(), &mut out);
        if hr >= 0 && !out.is_null() {
            Some(out)
        } else {
            None
        }
    }

    unsafe fn supports_msaa(&self, format: u32, samples: u32) -> bool {
        let check_ms: unsafe extern "system" fn(*mut c_void, u32, u32, *mut u32) -> HRESULT =
            std::mem::transmute(vtable_slot(self.device, 30));
        let mut levels: u32 = 0;
        check_ms(self.device, format, samples, &mut levels) >= 0 && levels > 0
    }

    unsafe fn update_cb<T: Copy>(&self, val: &T) -> bool {
        let map_fn: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            u32,
            u32,
            u32,
            *mut D3D11_MAPPED_SUBRESOURCE,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.context, 14));
        let unmap_fn: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
            std::mem::transmute(vtable_slot(self.context, 15));
        let mut mapped: D3D11_MAPPED_SUBRESOURCE = std::mem::zeroed();
        if map_fn(
            self.context,
            self.cb0,
            0,
            D3D11_MAP_WRITE_DISCARD,
            0,
            &mut mapped,
        ) < 0
            || mapped.pData.is_null()
        {
            return false;
        }
        ptr::copy_nonoverlapping(
            val as *const T as *const u8,
            mapped.pData as *mut u8,
            std::mem::size_of::<T>(),
        );
        unmap_fn(self.context, self.cb0, 0);
        true
    }

    unsafe fn upload_dynamic_buf(
        device: *mut c_void,
        context: *mut c_void,
        db: &mut DynamicBuf,
        bytes: &[u8],
    ) -> Option<(*mut c_void, u32)> {
        let len = bytes.len() as u32;
        if len == 0 {
            return None;
        }
        let aligned_used = (db.used + 15) & !15;
        let needs_grow = db.buf.is_null() || len > db.cap;
        if needs_grow {
            db.release();
            let new_cap = len.next_power_of_two().max(256 * 1024);
            let desc = D3D11_BUFFER_DESC {
                ByteWidth: new_cap,
                Usage: D3D11_USAGE_DYNAMIC,
                BindFlags: db.bind_flags,
                CPUAccessFlags: D3D11_CPU_ACCESS_WRITE,
                MiscFlags: 0,
                StructureByteStride: 0,
            };
            let create_buf: unsafe extern "system" fn(
                *mut c_void,
                *const D3D11_BUFFER_DESC,
                *const D3D11_SUBRESOURCE_DATA,
                *mut *mut c_void,
            ) -> HRESULT = std::mem::transmute(vtable_slot(device, 3));
            let mut buf: *mut c_void = ptr::null_mut();
            if create_buf(device, &desc, ptr::null(), &mut buf) < 0 || buf.is_null() {
                return None;
            }
            db.buf = buf;
            db.cap = new_cap;
            db.used = 0;
        }

        let (offset, map_type) = if !needs_grow && aligned_used + len <= db.cap && db.used > 0 {
            (aligned_used, D3D11_MAP_WRITE_NO_OVERWRITE)
        } else {
            (0, D3D11_MAP_WRITE_DISCARD)
        };

        let map_fn: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            u32,
            u32,
            u32,
            *mut D3D11_MAPPED_SUBRESOURCE,
        ) -> HRESULT = std::mem::transmute(vtable_slot(context, 14));
        let unmap_fn: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
            std::mem::transmute(vtable_slot(context, 15));
        let mut mapped: D3D11_MAPPED_SUBRESOURCE = std::mem::zeroed();
        if map_fn(context, db.buf, 0, map_type, 0, &mut mapped) < 0 || mapped.pData.is_null() {
            return None;
        }
        ptr::copy_nonoverlapping(
            bytes.as_ptr(),
            (mapped.pData as *mut u8).add(offset as usize),
            bytes.len(),
        );
        unmap_fn(context, db.buf, 0);
        db.used = offset + len;
        Some((db.buf, offset))
    }

    unsafe fn sync_mesh_buffer(
        device: *mut c_void,
        context: *mut c_void,
        buf: &mut *mut c_void,
        cap: &mut u32,
        bind_flags: u32,
        bytes: &[u8],
    ) -> bool {
        let len = bytes.len() as u32;
        if len == 0 {
            return true;
        }
        if !(*buf).is_null() && *cap >= len {
            let map_fn: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                u32,
                u32,
                *mut D3D11_MAPPED_SUBRESOURCE,
            ) -> HRESULT = std::mem::transmute(vtable_slot(context, 14));
            let unmap_fn: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
                std::mem::transmute(vtable_slot(context, 15));
            let mut mapped: D3D11_MAPPED_SUBRESOURCE = std::mem::zeroed();
            if map_fn(
                context,
                *buf,
                0,
                D3D11_MAP_WRITE_DISCARD,
                0,
                &mut mapped,
            ) >= 0
                && !mapped.pData.is_null()
            {
                ptr::copy_nonoverlapping(bytes.as_ptr(), mapped.pData as *mut u8, bytes.len());
                unmap_fn(context, *buf, 0);
                return true;
            }
            return false;
        }

        let new_cap = len.next_power_of_two().max(256);
        let desc = D3D11_BUFFER_DESC {
            ByteWidth: new_cap,
            Usage: D3D11_USAGE_DYNAMIC,
            BindFlags: bind_flags,
            CPUAccessFlags: D3D11_CPU_ACCESS_WRITE,
            MiscFlags: 0,
            StructureByteStride: 0,
        };
        let create_buf: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_BUFFER_DESC,
            *const D3D11_SUBRESOURCE_DATA,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 3));
        let mut new_buf: *mut c_void = ptr::null_mut();
        if create_buf(device, &desc, ptr::null(), &mut new_buf) < 0 || new_buf.is_null() {
            return false;
        }
        let map_fn: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            u32,
            u32,
            u32,
            *mut D3D11_MAPPED_SUBRESOURCE,
        ) -> HRESULT = std::mem::transmute(vtable_slot(context, 14));
        let unmap_fn: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
            std::mem::transmute(vtable_slot(context, 15));
        let mut mapped: D3D11_MAPPED_SUBRESOURCE = std::mem::zeroed();
        if map_fn(
            context,
            new_buf,
            0,
            D3D11_MAP_WRITE_DISCARD,
            0,
            &mut mapped,
        ) < 0
            || mapped.pData.is_null()
        {
            com_release(new_buf);
            return false;
        }
        ptr::copy_nonoverlapping(bytes.as_ptr(), mapped.pData as *mut u8, bytes.len());
        unmap_fn(context, new_buf, 0);
        com_release(*buf);
        *buf = new_buf;
        *cap = new_cap;
        true
    }

    #[inline]
    fn sampler_for(&self, tex: &D3d11TextureEntry, nearest_mag: bool) -> *mut c_void {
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
        self.samplers[idx]
    }

    unsafe fn make_offscreen(&self, w: u32, h: u32, with_stencil: bool) -> Option<D3d11Offscreen> {
        let nw = w.max(64);
        let nh = h.max(64);
        let color_desc = D3D11_TEXTURE2D_DESC {
            Width: nw,
            Height: nh,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE,
            CPUAccessFlags: 0,
            MiscFlags: 0,
        };
        let color_tex = self.create_tex2d(&color_desc, None)?;
        let Some(rtv) = self.create_rtv(color_tex) else {
            com_release(color_tex);
            return None;
        };
        let Some(srv) = self.create_srv_2d(color_tex, DXGI_FORMAT_B8G8R8A8_UNORM, 1) else {
            com_release(rtv);
            com_release(color_tex);
            return None;
        };
        let (ds_tex, dsv) = if with_stencil {
            let ds_desc = D3D11_TEXTURE2D_DESC {
                Width: nw,
                Height: nh,
                MipLevels: 1,
                ArraySize: 1,
                Format: DXGI_FORMAT_D24_UNORM_S8_UINT,
                SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                Usage: D3D11_USAGE_DEFAULT,
                BindFlags: D3D11_BIND_DEPTH_STENCIL,
                CPUAccessFlags: 0,
                MiscFlags: 0,
            };
            let Some(dt) = self.create_tex2d(&ds_desc, None) else {
                com_release(srv);
                com_release(rtv);
                com_release(color_tex);
                return None;
            };
            let Some(dv) = self.create_dsv(dt) else {
                com_release(dt);
                com_release(srv);
                com_release(rtv);
                com_release(color_tex);
                return None;
            };
            (dt, dv)
        } else {
            (ptr::null_mut(), ptr::null_mut())
        };
        Some(D3d11Offscreen {
            color_tex,
            rtv,
            srv,
            ds_tex,
            dsv,
            width: nw,
            height: nh,
        })
    }

    unsafe fn ensure_offscreen(
        &self,
        slot: &mut Option<D3d11Offscreen>,
        w: u32,
        h: u32,
        with_stencil: bool,
    ) -> bool {
        if let Some(existing) = slot.as_ref() {
            if existing.width >= w && existing.height >= h {
                return true;
            }
            let nw = w.max(existing.width).max(64);
            let nh = h.max(existing.height).max(64);
            let Some(rebuilt) = self.make_offscreen(nw, nh, with_stencil) else {
                return false;
            };
            *slot = Some(rebuilt);
            return true;
        }
        let Some(created) = self.make_offscreen(w.max(64), h.max(64), with_stencil) else {
            return false;
        };
        *slot = Some(created);
        true
    }

    unsafe fn ensure_snapshot(&mut self, w: u32, h: u32) -> bool {
        if !self.snapshot_tex.is_null() && self.snapshot_w >= w && self.snapshot_h >= h {
            return true;
        }
        let nw = w.max(self.snapshot_w).max(64);
        let nh = h.max(self.snapshot_h).max(64);
        let desc = D3D11_TEXTURE2D_DESC {
            Width: nw,
            Height: nh,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_SHADER_RESOURCE,
            CPUAccessFlags: 0,
            MiscFlags: 0,
        };
        let Some(tex) = self.create_tex2d(&desc, None) else { return false };
        let Some(srv) = self.create_srv_2d(tex, DXGI_FORMAT_B8G8R8A8_UNORM, 1) else {
            com_release(tex);
            return false;
        };
        com_release(self.snapshot_srv);
        com_release(self.snapshot_tex);
        self.snapshot_tex = tex;
        self.snapshot_srv = srv;
        self.snapshot_w = nw;
        self.snapshot_h = nh;
        true
    }

    unsafe fn unbind_ps_srvs(&self) {
        let nulls = [ptr::null_mut(); 3];
        let ps_srvs: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
            std::mem::transmute(vtable_slot(self.context, 8));
        ps_srvs(self.context, 0, 3, nulls.as_ptr());
    }

    unsafe fn unbind_render_targets(&self) {
        let om_rt: unsafe extern "system" fn(*mut c_void, u32, *const *mut c_void, *mut c_void) =
            std::mem::transmute(vtable_slot(self.context, 33));
        om_rt(self.context, 0, ptr::null(), ptr::null_mut());
    }
}

impl GpuBackend for D3d11Backend {
    type Target = D3d11Target;

    fn backend_kind(&self) -> i32 {
        BACKEND_D3D11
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
            if self.is_device_removed() {
                return None;
            }
            let mut padded_storage: Vec<Vec<u8>> = Vec::new();
            let mut init_data: Vec<D3D11_SUBRESOURCE_DATA> = Vec::with_capacity(mips.len());
            for mip in mips {
                let row_bytes = (mip.width as usize).checked_mul(4)?;
                let total = row_bytes.checked_mul(mip.height as usize)?;
                let ptr_data = if mip.bgra_premul.len() >= total {
                    mip.bgra_premul.as_ptr()
                } else {
                    let mut tmp = vec![0u8; total];
                    let n = mip.bgra_premul.len().min(total);
                    tmp[..n].copy_from_slice(&mip.bgra_premul[..n]);
                    padded_storage.push(tmp);
                    padded_storage.last().unwrap().as_ptr()
                };
                init_data.push(D3D11_SUBRESOURCE_DATA {
                    pSysMem: ptr_data as *const c_void,
                    SysMemPitch: row_bytes as u32,
                    SysMemSlicePitch: 0,
                });
            }
            let desc = D3D11_TEXTURE2D_DESC {
                Width: first.width,
                Height: first.height,
                MipLevels: mips.len() as u32,
                ArraySize: 1,
                Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                Usage: D3D11_USAGE_DEFAULT,
                BindFlags: D3D11_BIND_SHADER_RESOURCE,
                CPUAccessFlags: 0,
                MiscFlags: 0,
            };
            let tex = self.create_tex2d(&desc, Some(init_data.as_ptr()))?;
            let Some(srv) = self.create_srv_2d(tex, DXGI_FORMAT_B8G8R8A8_UNORM, mips.len() as u32)
            else {
                com_release(tex);
                return None;
            };
            let id = self.next_tex_id;
            self.next_tex_id = self.next_tex_id.checked_add(1)?;
            self.textures.insert(
                id,
                D3d11TextureEntry {
                    tex,
                    srv,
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
        let Some(row_bytes) = (w as usize).checked_mul(4) else { return false };
        let Some(total) = row_bytes.checked_mul(h as usize) else { return false };
        if bgra_premul.len() < total {
            return false;
        }
        unsafe {
            if self.is_device_removed() {
                return false;
            }
            let bx = D3D11_BOX {
                left: x,
                top: y,
                front: 0,
                right: x + w,
                bottom: y + h,
                back: 1,
            };
            let update_sub: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                *const D3D11_BOX,
                *const c_void,
                u32,
                u32,
            ) = std::mem::transmute(vtable_slot(self.context, 48));
            update_sub(
                self.context,
                entry.tex,
                0,
                &bx,
                bgra_premul.as_ptr() as *const c_void,
                row_bytes as u32,
                0,
            );
        }
        true
    }

    fn set_texture_filtering(&mut self, tex_id: u32, filtering: i32) -> bool {
        let Some(entry) = self.textures.get_mut(&tex_id) else { return false };
        entry.filtering = filtering;
        true
    }

    fn free_texture(&mut self, tex_id: u32) {
        self.textures.remove(&tex_id);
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
            let dev = self.device;
            let ctx = self.context;
            let entry = self.meshes.entry(mesh_id).or_default();
            if let Some(p) = positions {
                let bytes = std::slice::from_raw_parts(p.as_ptr() as *const u8, p.len() * 4);
                if !Self::sync_mesh_buffer(
                    dev,
                    ctx,
                    &mut entry.pos_buf,
                    &mut entry.pos_cap,
                    D3D11_BIND_VERTEX_BUFFER,
                    bytes,
                ) {
                    return false;
                }
            }
            if let Some(u) = uvs {
                let bytes = std::slice::from_raw_parts(u.as_ptr() as *const u8, u.len() * 4);
                if !Self::sync_mesh_buffer(
                    dev,
                    ctx,
                    &mut entry.uv_buf,
                    &mut entry.uv_cap,
                    D3D11_BIND_VERTEX_BUFFER,
                    bytes,
                ) {
                    return false;
                }
            }
            if let Some(idx) = indices {
                let bytes = std::slice::from_raw_parts(idx.as_ptr() as *const u8, idx.len() * 4);
                if !Self::sync_mesh_buffer(
                    dev,
                    ctx,
                    &mut entry.idx_buf,
                    &mut entry.idx_cap,
                    D3D11_BIND_INDEX_BUFFER,
                    bytes,
                ) {
                    return false;
                }
                entry.idx_count = idx.len() as u32;
            }
        }
        true
    }

    fn free_mesh(&mut self, mesh_id: u32) {
        self.meshes.remove(&mesh_id);
    }

    fn create_target(&mut self) -> Option<Self::Target> {
        Some(D3d11Target {
            capacity_width: 0,
            capacity_height: 0,
            effective_samples: 1,
            effective_scale: 1,
            resolve_tex: ptr::null_mut(),
            resolve_rtv: ptr::null_mut(),
            msaa_tex: ptr::null_mut(),
            msaa_rtv: ptr::null_mut(),
            ssaa_tex: ptr::null_mut(),
            ssaa_rtv: ptr::null_mut(),
            ssaa_srv: ptr::null_mut(),
            ds_tex: ptr::null_mut(),
            dsv: ptr::null_mut(),
            staging_tex: ptr::null_mut(),
            staging_w: 0,
            staging_h: 0,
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

        let eff_scale = if scale >= 2 && cap_w <= 8192 && cap_h <= 8192 {
            2
        } else {
            1
        };
        let eff_samples = unsafe {
            if eff_scale > 1 || samples <= 1 {
                1
            } else if samples >= 8
                && self.supports_msaa(DXGI_FORMAT_B8G8R8A8_UNORM, 8)
                && self.supports_msaa(DXGI_FORMAT_D24_UNORM_S8_UINT, 8)
            {
                8
            } else if samples >= 4
                && self.supports_msaa(DXGI_FORMAT_B8G8R8A8_UNORM, 4)
                && self.supports_msaa(DXGI_FORMAT_D24_UNORM_S8_UINT, 4)
            {
                4
            } else {
                1
            }
        };

        let needs_rebuild = target.resolve_tex.is_null()
            || cap_w != target.capacity_width
            || cap_h != target.capacity_height
            || eff_samples != target.effective_samples
            || eff_scale != target.effective_scale;

        if needs_rebuild {
            unsafe {
                self.unbind_ps_srvs();
                self.unbind_render_targets();
                target.release_all();

                let resolve_desc = D3D11_TEXTURE2D_DESC {
                    Width: cap_w,
                    Height: cap_h,
                    MipLevels: 1,
                    ArraySize: 1,
                    Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                    SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                    Usage: D3D11_USAGE_DEFAULT,
                    BindFlags: D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE,
                    CPUAccessFlags: 0,
                    MiscFlags: 0,
                };
                let Some(resolve_tex) = self.create_tex2d(&resolve_desc, None) else {
                    return None;
                };
                let Some(resolve_rtv) = self.create_rtv(resolve_tex) else {
                    com_release(resolve_tex);
                    return None;
                };
                target.resolve_tex = resolve_tex;
                target.resolve_rtv = resolve_rtv;

                let draw_w = cap_w * eff_scale;
                let draw_h = cap_h * eff_scale;

                if eff_samples > 1 {
                    let msaa_desc = D3D11_TEXTURE2D_DESC {
                        Width: draw_w,
                        Height: draw_h,
                        MipLevels: 1,
                        ArraySize: 1,
                        Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                        SampleDesc: DXGI_SAMPLE_DESC {
                            Count: eff_samples,
                            Quality: 0,
                        },
                        Usage: D3D11_USAGE_DEFAULT,
                        BindFlags: D3D11_BIND_RENDER_TARGET,
                        CPUAccessFlags: 0,
                        MiscFlags: 0,
                    };
                    let Some(msaa_tex) = self.create_tex2d(&msaa_desc, None) else {
                        target.release_all();
                        return None;
                    };
                    let Some(msaa_rtv) = self.create_rtv(msaa_tex) else {
                        com_release(msaa_tex);
                        target.release_all();
                        return None;
                    };
                    target.msaa_tex = msaa_tex;
                    target.msaa_rtv = msaa_rtv;
                } else if eff_scale > 1 {
                    let ssaa_desc = D3D11_TEXTURE2D_DESC {
                        Width: draw_w,
                        Height: draw_h,
                        MipLevels: 1,
                        ArraySize: 1,
                        Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                        SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                        Usage: D3D11_USAGE_DEFAULT,
                        BindFlags: D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE,
                        CPUAccessFlags: 0,
                        MiscFlags: 0,
                    };
                    let Some(ssaa_tex) = self.create_tex2d(&ssaa_desc, None) else {
                        target.release_all();
                        return None;
                    };
                    let Some(ssaa_rtv) = self.create_rtv(ssaa_tex) else {
                        com_release(ssaa_tex);
                        target.release_all();
                        return None;
                    };
                    let Some(ssaa_srv) =
                        self.create_srv_2d(ssaa_tex, DXGI_FORMAT_B8G8R8A8_UNORM, 1)
                    else {
                        com_release(ssaa_rtv);
                        com_release(ssaa_tex);
                        target.release_all();
                        return None;
                    };
                    target.ssaa_tex = ssaa_tex;
                    target.ssaa_rtv = ssaa_rtv;
                    target.ssaa_srv = ssaa_srv;
                }

                let ds_desc = D3D11_TEXTURE2D_DESC {
                    Width: draw_w,
                    Height: draw_h,
                    MipLevels: 1,
                    ArraySize: 1,
                    Format: DXGI_FORMAT_D24_UNORM_S8_UINT,
                    SampleDesc: DXGI_SAMPLE_DESC {
                        Count: eff_samples,
                        Quality: 0,
                    },
                    Usage: D3D11_USAGE_DEFAULT,
                    BindFlags: D3D11_BIND_DEPTH_STENCIL,
                    CPUAccessFlags: 0,
                    MiscFlags: 0,
                };
                let Some(ds_tex) = self.create_tex2d(&ds_desc, None) else {
                    target.release_all();
                    return None;
                };
                let Some(dsv) = self.create_dsv(ds_tex) else {
                    com_release(ds_tex);
                    target.release_all();
                    return None;
                };
                target.ds_tex = ds_tex;
                target.dsv = dsv;
                target.capacity_width = cap_w;
                target.capacity_height = cap_h;
                target.effective_samples = eff_samples;
                target.effective_scale = eff_scale;
            }
        }

        Some(TargetInfo {
            native_texture: target.resolve_tex as u64,
            capacity_width: target.capacity_width,
            capacity_height: target.capacity_height,
            native_format: DXGI_FORMAT_B8G8R8A8_UNORM as i32,
            effective_samples: target.effective_samples,
            effective_scale: target.effective_scale,
        })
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
        if target.resolve_tex.is_null()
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
            if target.staging_tex.is_null() || target.staging_w < width || target.staging_h < height
            {
                com_release(target.staging_tex);
                target.staging_tex = ptr::null_mut();
                let sw = width.max(target.staging_w);
                let sh = height.max(target.staging_h);
                let desc = D3D11_TEXTURE2D_DESC {
                    Width: sw,
                    Height: sh,
                    MipLevels: 1,
                    ArraySize: 1,
                    Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                    SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                    Usage: D3D11_USAGE_STAGING,
                    BindFlags: 0,
                    CPUAccessFlags: D3D11_CPU_ACCESS_READ,
                    MiscFlags: 0,
                };
                let Some(st) = self.create_tex2d(&desc, None) else { return false };
                target.staging_tex = st;
                target.staging_w = sw;
                target.staging_h = sh;
            }

            let copy_sub: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                u32,
                u32,
                u32,
                *mut c_void,
                u32,
                *const D3D11_BOX,
            ) = std::mem::transmute(vtable_slot(self.context, 46));
            let bx = D3D11_BOX {
                left: 0,
                top: 0,
                front: 0,
                right: width,
                bottom: height,
                back: 1,
            };
            copy_sub(
                self.context,
                target.staging_tex,
                0,
                0,
                0,
                0,
                target.resolve_tex,
                0,
                &bx,
            );

            let map_fn: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                u32,
                u32,
                *mut D3D11_MAPPED_SUBRESOURCE,
            ) -> HRESULT = std::mem::transmute(vtable_slot(self.context, 14));
            let unmap_fn: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
                std::mem::transmute(vtable_slot(self.context, 15));
            let mut mapped: D3D11_MAPPED_SUBRESOURCE = std::mem::zeroed();
            if map_fn(
                self.context,
                target.staging_tex,
                0,
                D3D11_MAP_READ,
                0,
                &mut mapped,
            ) < 0
                || mapped.pData.is_null()
            {
                return false;
            }

            // Swizzle BGRA8 premul -> RGBA8 premul.
            let row_pitch = mapped.RowPitch as usize;
            let src_base = mapped.pData as *const u8;
            for r in 0..h {
                let src_row = std::slice::from_raw_parts(src_base.add(r * row_pitch), w * 4);
                let dst_row = &mut out_rgba_premul[r * w * 4..(r + 1) * w * 4];
                for (s, d) in src_row.chunks_exact(4).zip(dst_row.chunks_exact_mut(4)) {
                    d[0] = s[2];
                    d[1] = s[1];
                    d[2] = s[0];
                    d[3] = s[3];
                }
            }
            unmap_fn(self.context, target.staging_tex, 0);
            !self.is_device_removed()
        }
    }

    fn destroy_target(&mut self, mut target: Self::Target) {
        unsafe {
            self.unbind_ps_srvs();
            self.unbind_render_targets();
        }
        target.release_all();
    }

    fn execute_frame(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        scratch: &FrameScratch,
        ops: &[LowOp],
    ) -> bool {
        if target.resolve_tex.is_null() {
            return false;
        }
        let scale = target.effective_scale.max(1);
        let draw_w = width.max(1) * scale;
        let draw_h = height.max(1) * scale;

        unsafe {
            if self.is_device_removed() {
                return false;
            }

            // Reset per-frame inline cursors so the first upload per frame uses DISCARD.
            self.inline_pos_vb.used = 0;
            self.inline_uv_vb.used = 0;
            self.inline_idx_ib.used = 0;
            self.inline_inst_vb.used = 0;

            let ctx = self.context;
            let vs_set_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 7));
            let ps_set_srvs: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 8));
            let ps_set_shader: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const *mut c_void,
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 9));
            let ps_set_samplers: unsafe extern "system" fn(
                *mut c_void,
                u32,
                u32,
                *const *mut c_void,
            ) = std::mem::transmute(vtable_slot(ctx, 10));
            let vs_set_shader: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const *mut c_void,
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 11));
            let draw_indexed: unsafe extern "system" fn(*mut c_void, u32, u32, i32) =
                std::mem::transmute(vtable_slot(ctx, 12));
            let draw: unsafe extern "system" fn(*mut c_void, u32, u32) =
                std::mem::transmute(vtable_slot(ctx, 13));
            let ps_set_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 16));
            let ia_set_il: unsafe extern "system" fn(*mut c_void, *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 17));
            let ia_set_vb: unsafe extern "system" fn(
                *mut c_void,
                u32,
                u32,
                *const *mut c_void,
                *const u32,
                *const u32,
            ) = std::mem::transmute(vtable_slot(ctx, 18));
            let ia_set_ib: unsafe extern "system" fn(*mut c_void, *mut c_void, u32, u32) =
                std::mem::transmute(vtable_slot(ctx, 19));
            let draw_instanced: unsafe extern "system" fn(*mut c_void, u32, u32, u32, u32) =
                std::mem::transmute(vtable_slot(ctx, 21));
            let ia_set_topo: unsafe extern "system" fn(*mut c_void, u32) =
                std::mem::transmute(vtable_slot(ctx, 24));
            let om_set_rt: unsafe extern "system" fn(
                *mut c_void,
                u32,
                *const *mut c_void,
                *mut c_void,
            ) = std::mem::transmute(vtable_slot(ctx, 33));
            let om_set_blend: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const [f32; 4],
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 35));
            let om_set_ds: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
                std::mem::transmute(vtable_slot(ctx, 36));
            let rs_set_state: unsafe extern "system" fn(*mut c_void, *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 43));
            let rs_set_vp: unsafe extern "system" fn(*mut c_void, u32, *const D3D11_VIEWPORT) =
                std::mem::transmute(vtable_slot(ctx, 44));
            let rs_set_sc: unsafe extern "system" fn(*mut c_void, u32, *const D3D11_RECT) =
                std::mem::transmute(vtable_slot(ctx, 45));
            let copy_sub: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                u32,
                u32,
                u32,
                *mut c_void,
                u32,
                *const D3D11_BOX,
            ) = std::mem::transmute(vtable_slot(ctx, 46));
            let clear_rtv: unsafe extern "system" fn(*mut c_void, *mut c_void, *const [f32; 4]) =
                std::mem::transmute(vtable_slot(ctx, 50));
            let clear_dsv: unsafe extern "system" fn(*mut c_void, *mut c_void, u32, f32, u8) =
                std::mem::transmute(vtable_slot(ctx, 53));
            let resolve_sub: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                *mut c_void,
                u32,
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 57));

            // Unbind any host SRVs on slots 0..3 before binding our RTVs (prevents D3D11 hazards).
            let null_srvs = [ptr::null_mut(); 3];
            ps_set_srvs(ctx, 0, 3, null_srvs.as_ptr());

            // Bind our shared constant buffer to b0 for both VS and PS.
            let cb_arr = [self.cb0];
            vs_set_cb(ctx, 0, 1, cb_arr.as_ptr());
            ps_set_cb(ctx, 0, 1, cb_arr.as_ptr());

            let vp = D3D11_VIEWPORT {
                TopLeftX: 0.0,
                TopLeftY: 0.0,
                Width: draw_w as f32,
                Height: draw_h as f32,
                MinDepth: 0.0,
                MaxDepth: 1.0,
            };
            rs_set_vp(ctx, 1, &vp);

            let zero_rgba = [0.0f32; 4];
            let blend_factor = [0.0f32; 4];
            let linear_samp = self.samplers[2];

            let mut active_pass = PassTarget::Root;
            let mut active_msaa = target.effective_samples > 1;
            let mut active_dsv: *mut c_void = ptr::null_mut();

            let bind_pass = |this: &mut Self,
                             pass: PassTarget|
             -> Option<(*mut c_void, *mut c_void, bool)> {
                // Always unbind PS SRVs before binding an RTV so a previously sampled mask/layer
                // cannot trigger a D3D11 SRV/RTV simultaneous-bind hazard.
                ps_set_srvs(ctx, 0, 3, null_srvs.as_ptr());
                match pass {
                    PassTarget::Root => {
                        let rtv = if target.effective_samples > 1 {
                            target.msaa_rtv
                        } else if target.effective_scale > 1 {
                            target.ssaa_rtv
                        } else {
                            target.resolve_rtv
                        };
                        if rtv.is_null() {
                            return None;
                        }
                        om_set_rt(ctx, 1, &rtv, target.dsv);
                        Some((rtv, target.dsv, target.effective_samples > 1))
                    }
                    PassTarget::Layer(d) => {
                        while this.layers.len() <= d as usize {
                            let created = this.make_offscreen(draw_w, draw_h, true)?;
                            this.layers.push(created);
                        }
                        if this.layers[d as usize].width < draw_w
                            || this.layers[d as usize].height < draw_h
                        {
                            let nw = draw_w.max(this.layers[d as usize].width);
                            let nh = draw_h.max(this.layers[d as usize].height);
                            let rebuilt = this.make_offscreen(nw, nh, true)?;
                            this.layers[d as usize] = rebuilt;
                        }
                        let l = &this.layers[d as usize];
                        let rtv = l.rtv;
                        let dsv = l.dsv;
                        om_set_rt(ctx, 1, &rtv, dsv);
                        Some((rtv, dsv, false))
                    }
                    PassTarget::Mask => {
                        let mut m = this.mask_offscreen.take();
                        let ok = this.ensure_offscreen(&mut m, draw_w, draw_h, false);
                        this.mask_offscreen = m;
                        if !ok {
                            return None;
                        }
                        let rtv = this.mask_offscreen.as_ref()?.rtv;
                        om_set_rt(ctx, 1, &rtv, ptr::null_mut());
                        Some((rtv, ptr::null_mut(), false))
                    }
                }
            };

            for op in ops {
                match *op {
                    LowOp::BeginPass {
                        pass,
                        clear_color,
                        clear_stencil,
                    } => {
                        active_pass = pass;
                        let Some((rtv, dsv, msaa)) = bind_pass(self, pass) else {
                            self.unbind_ps_srvs();
                            self.unbind_render_targets();
                            return false;
                        };
                        active_msaa = msaa;
                        active_dsv = dsv;

                        if let Some(rect) = clear_color {
                            if rect[0] == 0
                                && rect[1] == 0
                                && rect[2] >= draw_w
                                && rect[3] >= draw_h
                            {
                                clear_rtv(ctx, rtv, &zero_rgba);
                            } else if rect[2] > 0 && rect[3] > 0 {
                                // D3D11 ClearRenderTargetView clears the entire RTV; emulate an exact
                                // scissored sub-rect clear via a solid-zero overwrite triangle.
                                let uni = MeshUniforms {
                                    transform: [draw_w as f32, 0.0, draw_h as f32, 0.0],
                                    target_size: [draw_w as f32, draw_h as f32],
                                    _pad0: [0.0; 2],
                                    solid_rgba: [0.0; 4],
                                    mult_opacity: [1.0; 4],
                                    screen_flags: [0.0; 4],
                                    shader_kind: 1, // SolidColor
                                    flip_y: 0,
                                    _pad1: 0,
                                    _pad2: 0,
                                    homog_row0: [0.0; 4],
                                    homog_row1: [0.0; 4],
                                    homog_row2: [0.0; 4],
                                };
                                if self.update_cb(&uni) {
                                    let sc = D3D11_RECT {
                                        left: rect[0] as i32,
                                        top: rect[1] as i32,
                                        right: (rect[0] + rect[2]) as i32,
                                        bottom: (rect[1] + rect[3]) as i32,
                                    };
                                    rs_set_sc(ctx, 1, &sc);
                                    rs_set_state(ctx, self.rs_states[0][usize::from(active_msaa)]);
                                    om_set_blend(
                                        ctx,
                                        self.blend_states[0][1],
                                        &blend_factor,
                                        0xffffffff,
                                    );
                                    om_set_ds(ctx, self.ds_states[0], 0);
                                    ia_set_il(ctx, self.il_mesh);
                                    ia_set_topo(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                                    vs_set_shader(ctx, self.vs_mesh, ptr::null(), 0);
                                    ps_set_shader(ctx, self.ps_mesh, ptr::null(), 0);
                                    let vbs = [self.clear_tri_vb, self.clear_tri_vb];
                                    let strides = [8u32, 8u32];
                                    let offsets = [0u32, 0u32];
                                    ia_set_vb(ctx, 0, 2, vbs.as_ptr(), strides.as_ptr(), offsets.as_ptr());
                                    draw(ctx, 3, 0);
                                }
                            }
                        }

                        if clear_stencil && !active_dsv.is_null() {
                            clear_dsv(ctx, active_dsv, D3D11_CLEAR_STENCIL, 1.0, 0);
                        }
                    }
                    LowOp::ClearStencil => {
                        if !active_dsv.is_null() {
                            clear_dsv(ctx, active_dsv, D3D11_CLEAR_STENCIL, 1.0, 0);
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
                        let (pos_buf, pos_off, uv_buf, uv_off, idx_buf, idx_off, idx_count) =
                            match source {
                                TriSource::CachedMesh(id) => {
                                    let Some(m) = self.meshes.get(&id) else { continue };
                                    if m.idx_count == 0
                                        || m.pos_buf.is_null()
                                        || m.uv_buf.is_null()
                                        || m.idx_buf.is_null()
                                    {
                                        continue;
                                    }
                                    (m.pos_buf, 0, m.uv_buf, 0, m.idx_buf, 0, m.idx_count)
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
                                    let idx_bytes = std::slice::from_raw_parts(
                                        scratch.indices[idx_offset..].as_ptr() as *const u8,
                                        idx_len * 4,
                                    );
                                    let Some((pb, po)) = Self::upload_dynamic_buf(
                                        self.device,
                                        ctx,
                                        &mut self.inline_pos_vb,
                                        pos_bytes,
                                    ) else {
                                        continue;
                                    };
                                    let (ub, uo) = if uv_len > 0 {
                                        let uv_bytes = std::slice::from_raw_parts(
                                            scratch.floats[uv_offset..].as_ptr() as *const u8,
                                            uv_len * 4,
                                        );
                                        let Some(u) = Self::upload_dynamic_buf(
                                            self.device,
                                            ctx,
                                            &mut self.inline_uv_vb,
                                            uv_bytes,
                                        ) else {
                                            continue;
                                        };
                                        u
                                    } else {
                                        (pb, po)
                                    };
                                    let Some((ib, io)) = Self::upload_dynamic_buf(
                                        self.device,
                                        ctx,
                                        &mut self.inline_idx_ib,
                                        idx_bytes,
                                    ) else {
                                        continue;
                                    };
                                    (pb, po, ub, uo, ib, io, idx_len as u32)
                                }
                            };

                        let (tex_srv, samp0) = if texture_id != 0 {
                            let Some(te) = self.textures.get(&texture_id) else { continue };
                            (te.srv, self.sampler_for(te, nearest_mag))
                        } else {
                            (self.dummy_srv, self.samplers[0])
                        };

                        let mask_srv = if !matches!(mask, MaskSampling::None)
                            && !matches!(active_pass, PassTarget::Mask)
                        {
                            self.mask_offscreen
                                .as_ref()
                                .map_or(self.dummy_srv, |m| m.srv)
                        } else {
                            self.dummy_srv
                        };

                        let (shader_kind, solid_rgba, surf_srv, flip_y, h0, h1, h2) = match shader {
                            MeshShaderMode::Textured => (
                                0,
                                [0.0; 4],
                                self.dummy_srv,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::SolidColor(rgba) => (
                                1,
                                rgba,
                                self.dummy_srv,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::MaskAlpha => (
                                2,
                                [0.0; 4],
                                self.dummy_srv,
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
                                    se.srv,
                                    if flip_y { 1 } else { 0 },
                                    [homography_inv[0], homography_inv[1], homography_inv[2], 0.0],
                                    [homography_inv[3], homography_inv[4], homography_inv[5], 0.0],
                                    [homography_inv[6], homography_inv[7], homography_inv[8], 0.0],
                                )
                            }
                        };

                        let (st_idx, st_ref) = if active_dsv.is_null() {
                            (0usize, 0u32)
                        } else {
                            match stencil {
                                StencilMode::Disabled => (0, 0),
                                StencilMode::WriteOne => (1, 1),
                                StencilMode::TestEqualOne => (2, 1),
                                StencilMode::InvertEvenOdd => (3, 0),
                                StencilMode::CoverEvenOddAndZero => (4, 0),
                            }
                        };
                        let blend_idx = match blend {
                            HwBlend::SourceOver => 1usize,
                            HwBlend::CubismAdd => 2,
                            HwBlend::CubismMultiply => 3,
                        };
                        let cull_idx = match cull {
                            CullMode::None => 0usize,
                            CullMode::BackCcwFront => 1,
                            CullMode::FrontCwFront => 2,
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
                        if !self.update_cb(&uni) {
                            continue;
                        }

                        let sc = D3D11_RECT {
                            left: scissor[0] as i32,
                            top: scissor[1] as i32,
                            right: (scissor[0] + scissor[2]) as i32,
                            bottom: (scissor[1] + scissor[3]) as i32,
                        };
                        rs_set_sc(ctx, 1, &sc);
                        rs_set_state(ctx, self.rs_states[cull_idx][usize::from(active_msaa)]);
                        om_set_blend(
                            ctx,
                            self.blend_states[blend_idx][usize::from(color_write)],
                            &blend_factor,
                            0xffffffff,
                        );
                        om_set_ds(ctx, self.ds_states[st_idx], st_ref);
                        ia_set_il(ctx, self.il_mesh);
                        ia_set_topo(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        vs_set_shader(ctx, self.vs_mesh, ptr::null(), 0);
                        ps_set_shader(ctx, self.ps_mesh, ptr::null(), 0);
                        let srvs = [tex_srv, mask_srv, surf_srv];
                        ps_set_srvs(ctx, 0, 3, srvs.as_ptr());
                        let samps = [samp0, linear_samp];
                        ps_set_samplers(ctx, 0, 2, samps.as_ptr());
                        let vbs = [pos_buf, uv_buf];
                        let strides = [8u32, 8u32];
                        let offsets = [pos_off, uv_off];
                        ia_set_vb(ctx, 0, 2, vbs.as_ptr(), strides.as_ptr(), offsets.as_ptr());
                        ia_set_ib(ctx, idx_buf, DXGI_FORMAT_R32_UINT, idx_off);
                        draw_indexed(ctx, idx_count, 0, 0);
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
                        if !self.ensure_snapshot(draw_w, draw_h) {
                            continue;
                        }

                        // Unbind RTVs and SRVs before copying/resolving into `snapshot_tex`.
                        ps_set_srvs(ctx, 0, 3, null_srvs.as_ptr());
                        om_set_rt(ctx, 0, ptr::null(), ptr::null_mut());

                        match dst {
                            PassTarget::Root if target.effective_samples > 1 => {
                                resolve_sub(
                                    ctx,
                                    target.resolve_tex,
                                    0,
                                    target.msaa_tex,
                                    0,
                                    DXGI_FORMAT_B8G8R8A8_UNORM,
                                );
                                let max_w = target.capacity_width.min(self.snapshot_w);
                                let max_h = target.capacity_height.min(self.snapshot_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                if left < right && top < bottom {
                                    let bx = D3D11_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_sub(
                                        ctx,
                                        self.snapshot_tex,
                                        0,
                                        left,
                                        top,
                                        0,
                                        target.resolve_tex,
                                        0,
                                        &bx,
                                    );
                                }
                            }
                            PassTarget::Root => {
                                let src_tex = if target.effective_scale > 1 {
                                    target.ssaa_tex
                                } else {
                                    target.resolve_tex
                                };
                                let max_w = (target.capacity_width * scale).min(self.snapshot_w);
                                let max_h = (target.capacity_height * scale).min(self.snapshot_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                if left < right && top < bottom {
                                    let bx = D3D11_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_sub(
                                        ctx,
                                        self.snapshot_tex,
                                        0,
                                        left,
                                        top,
                                        0,
                                        src_tex,
                                        0,
                                        &bx,
                                    );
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
                                    let bx = D3D11_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_sub(
                                        ctx,
                                        self.snapshot_tex,
                                        0,
                                        left,
                                        top,
                                        0,
                                        self.layers[d as usize].color_tex,
                                        0,
                                        &bx,
                                    );
                                }
                            }
                            PassTarget::Mask => continue,
                        }

                        active_pass = dst;
                        let Some((_, dsv, msaa)) = bind_pass(self, dst) else {
                            self.unbind_ps_srvs();
                            self.unbind_render_targets();
                            return false;
                        };
                        active_msaa = msaa;
                        active_dsv = dsv;

                        let src_srv = self.layers[src_depth as usize].srv;
                        let mask_srv = if matches!(mask, MaskSampling::None) {
                            self.dummy_srv
                        } else {
                            self.mask_offscreen
                                .as_ref()
                                .map_or(self.dummy_srv, |m| m.srv)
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
                        if !self.update_cb(&uni) {
                            continue;
                        }

                        let sc = D3D11_RECT {
                            left: scissor[0] as i32,
                            top: scissor[1] as i32,
                            right: (scissor[0] + scissor[2]) as i32,
                            bottom: (scissor[1] + scissor[3]) as i32,
                        };
                        rs_set_sc(ctx, 1, &sc);
                        rs_set_state(ctx, self.rs_states[0][usize::from(active_msaa)]);
                        om_set_blend(ctx, self.blend_states[0][1], &blend_factor, 0xffffffff);
                        om_set_ds(ctx, self.ds_states[0], 0);
                        ia_set_il(ctx, ptr::null_mut());
                        ia_set_topo(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        vs_set_shader(ctx, self.vs_full, ptr::null(), 0);
                        ps_set_shader(ctx, self.ps_comp, ptr::null(), 0);
                        let srvs = [src_srv, self.snapshot_srv, mask_srv];
                        ps_set_srvs(ctx, 0, 3, srvs.as_ptr());
                        let samps = [linear_samp, linear_samp];
                        ps_set_samplers(ctx, 0, 2, samps.as_ptr());
                        draw(ctx, 3, 0);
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
                        let Some((vb, vo)) = Self::upload_dynamic_buf(
                            self.device,
                            ctx,
                            &mut self.inline_inst_vb,
                            seg_bytes,
                        ) else {
                            continue;
                        };
                        let uni = LineUniforms {
                            transform,
                            target_size: [draw_w as f32, draw_h as f32],
                            width_px,
                            once_flag: if once_stencil { 1.0 } else { 0.0 },
                            color_premul,
                        };
                        if !self.update_cb(&uni) {
                            continue;
                        }
                        let st_idx = if once_stencil && !active_dsv.is_null() {
                            5usize
                        } else {
                            0
                        };
                        let sc = D3D11_RECT {
                            left: scissor[0] as i32,
                            top: scissor[1] as i32,
                            right: (scissor[0] + scissor[2]) as i32,
                            bottom: (scissor[1] + scissor[3]) as i32,
                        };
                        rs_set_sc(ctx, 1, &sc);
                        rs_set_state(ctx, self.rs_states[0][usize::from(active_msaa)]);
                        om_set_blend(ctx, self.blend_states[1][1], &blend_factor, 0xffffffff);
                        om_set_ds(ctx, self.ds_states[st_idx], 0);
                        ia_set_il(ctx, self.il_line);
                        ia_set_topo(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP);
                        vs_set_shader(ctx, self.vs_line, ptr::null(), 0);
                        ps_set_shader(ctx, self.ps_line, ptr::null(), 0);
                        let stride = 16u32;
                        ia_set_vb(ctx, 0, 1, &vb, &stride, &vo);
                        draw_instanced(ctx, 4, seg_count as u32, 0, 0);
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
                        let Some((vb, vo)) = Self::upload_dynamic_buf(
                            self.device,
                            ctx,
                            &mut self.inline_inst_vb,
                            pt_bytes,
                        ) else {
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
                        if !self.update_cb(&uni) {
                            continue;
                        }
                        let st_idx = if once_stencil && !active_dsv.is_null() {
                            5usize
                        } else {
                            0
                        };
                        let sc = D3D11_RECT {
                            left: scissor[0] as i32,
                            top: scissor[1] as i32,
                            right: (scissor[0] + scissor[2]) as i32,
                            bottom: (scissor[1] + scissor[3]) as i32,
                        };
                        rs_set_sc(ctx, 1, &sc);
                        rs_set_state(ctx, self.rs_states[0][usize::from(active_msaa)]);
                        om_set_blend(ctx, self.blend_states[1][1], &blend_factor, 0xffffffff);
                        om_set_ds(ctx, self.ds_states[st_idx], 0);
                        ia_set_il(ctx, self.il_point);
                        ia_set_topo(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP);
                        vs_set_shader(ctx, self.vs_point, ptr::null(), 0);
                        ps_set_shader(ctx, self.ps_point, ptr::null(), 0);
                        let stride = 8u32;
                        ia_set_vb(ctx, 0, 1, &vb, &stride, &vo);
                        draw_instanced(ctx, 4, pt_count as u32, 0, 0);
                    }
                }
            }

            let _ = active_pass;

            // Unbind RTVs & SRVs before final resolve/downsample and before returning to host.
            ps_set_srvs(ctx, 0, 3, null_srvs.as_ptr());
            om_set_rt(ctx, 0, ptr::null(), ptr::null_mut());

            if target.effective_samples > 1 && !target.msaa_tex.is_null() {
                resolve_sub(
                    ctx,
                    target.resolve_tex,
                    0,
                    target.msaa_tex,
                    0,
                    DXGI_FORMAT_B8G8R8A8_UNORM,
                );
            } else if scale == 2
                && !target.ssaa_tex.is_null()
                && !target.ssaa_srv.is_null()
                && !target.resolve_rtv.is_null()
            {
                let rtv = target.resolve_rtv;
                om_set_rt(ctx, 1, &rtv, ptr::null_mut());
                clear_rtv(ctx, rtv, &zero_rgba);
                let out_w = width.max(1);
                let out_h = height.max(1);
                let ds_vp = D3D11_VIEWPORT {
                    TopLeftX: 0.0,
                    TopLeftY: 0.0,
                    Width: out_w as f32,
                    Height: out_h as f32,
                    MinDepth: 0.0,
                    MaxDepth: 1.0,
                };
                let ds_sc = D3D11_RECT {
                    left: 0,
                    top: 0,
                    right: out_w as i32,
                    bottom: out_h as i32,
                };
                rs_set_vp(ctx, 1, &ds_vp);
                rs_set_sc(ctx, 1, &ds_sc);
                rs_set_state(ctx, self.rs_states[0][0]);
                om_set_blend(ctx, self.blend_states[0][1], &blend_factor, 0xffffffff);
                om_set_ds(ctx, self.ds_states[0], 0);
                ia_set_il(ctx, ptr::null_mut());
                ia_set_topo(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                vs_set_shader(ctx, self.vs_full, ptr::null(), 0);
                ps_set_shader(ctx, self.ps_down, ptr::null(), 0);
                let uni = DownsampleUniforms {
                    inv_src_size: [
                        1.0 / (target.capacity_width * 2) as f32,
                        1.0 / (target.capacity_height * 2) as f32,
                    ],
                    _pad: [0.0; 2],
                };
                if self.update_cb(&uni) {
                    let srvs = [target.ssaa_srv, self.dummy_srv, self.dummy_srv];
                    ps_set_srvs(ctx, 0, 3, srvs.as_ptr());
                    let samps = [linear_samp, linear_samp];
                    ps_set_samplers(ctx, 0, 2, samps.as_ptr());
                    draw(ctx, 3, 0);
                }
                ps_set_srvs(ctx, 0, 3, null_srvs.as_ptr());
                om_set_rt(ctx, 0, ptr::null(), ptr::null_mut());
            }

            !self.is_device_removed()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::gpu::{
        software::SoftwareBackend, GpuEngine, CMD_BEGIN_GROUP, CMD_DRAW_LEAF, CMD_END_GROUP,
        CMD_FILL_BATCH, CMD_LINE_BATCH, CMD_POINT_BATCH, CMD_TEXTURE_QUAD, LEAF_FLAG_INVERT_MASK,
        PIXEL_RGBA8_PREMUL, PIXEL_RGBA8_STRAIGHT, QUAD_FLAG_NEAREST_MAG,
    };

    fn push_leaf(
        words: &mut Vec<u32>,
        mesh_id: u32,
        texture_id: u32,
        blend_mode: u32,
        flags: u32,
        opacity: f32,
        masks: &[(u32, u32)],
    ) {
        words.push(CMD_DRAW_LEAF);
        words.push(mesh_id);
        words.push(texture_id);
        words.push(blend_mode);
        words.push(0); // alpha_mode = Over
        words.push(flags);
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
    fn d3d11_standalone_masks_groups_lines_points_msaa_ssaa_and_software_parity() {
        let backend = D3d11Backend::new(0, 0).expect("standalone D3d11Backend::new(0, 0) must work");
        assert_eq!(backend.backend_kind(), BACKEND_D3D11);
        assert!(
            !backend.adapter_name_cstr().to_bytes().is_empty(),
            "adapter name must be non-empty"
        );
        assert_eq!(unsafe { backend.device_removed_reason() }, 0);

        let mut d3d = GpuEngine::new(backend);
        let mut sw = GpuEngine::new(SoftwareBackend::new());

        let mut red = vec![0u8; 16 * 16 * 4];
        let mut blue = vec![0u8; 16 * 16 * 4];
        let mut mask = vec![0u8; 16 * 16 * 4];
        for i in 0..(16 * 16) {
            red[i * 4..i * 4 + 4].copy_from_slice(&[220, 40, 60, 255]);
            blue[i * 4..i * 4 + 4].copy_from_slice(&[40, 120, 240, 255]);
            let x = i % 16;
            let a = if x < 8 { 255 } else { 0 };
            mask[i * 4..i * 4 + 4].copy_from_slice(&[255, 255, 255, a]);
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

        // Sub-rect texture update
        let patch = [220u8, 40, 60, 255].repeat(16);
        assert!(d3d.update_texture(d3d_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
        assert!(sw.update_texture(sw_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
        assert!(d3d.backend.set_texture_filtering(d3d_red, FILTER_ANISO_4X));

        let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
        let idx = [0u32, 2, 1, 1, 2, 3];
        let full_pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
        assert!(d3d.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
        assert!(d3d.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));
        assert!(sw.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
        assert!(sw.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));

        let mut d3d_tgt = d3d.backend.create_target().unwrap();
        let mut sw_tgt = sw.backend.create_target().unwrap();

        let configs = [(64u32, 64u32, 0u32, 1u32), (64, 64, 4, 1), (64, 64, 0, 2), (96, 80, 0, 1)];
        for (step, &(w, h, samples, scale)) in configs.iter().enumerate() {
            let dx = (step * 2) as f32;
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
            assert_ne!(info.native_texture, 0);
            assert_eq!(info.native_format, DXGI_FORMAT_B8G8R8A8_UNORM as i32);
            let _ = sw
                .backend
                .ensure_target(&mut sw_tgt, w, h, 0, info.effective_scale);

            let build_cmds = |t_red: u32, t_blue: u32, t_mask: u32| {
                let mut cmds = Vec::new();
                push_leaf(&mut cmds, 1, t_red, 0, 0, 1.0, &[]);
                cmds.push(CMD_BEGIN_GROUP);
                cmds.push(10); // Screen blend (isolated offscreen composite pass)
                cmds.push(0);
                cmds.push(0);
                cmds.push(0.85f32.to_bits());
                cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
                cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
                cmds.push(1);
                cmds.push(1);
                cmds.push(t_mask);
                push_leaf(&mut cmds, 2, t_blue, 0, 0, 1.0, &[]);
                cmds.push(CMD_END_GROUP);
                // Antialiased line
                cmds.push(CMD_LINE_BATCH);
                cmds.push(0xFFFF_FFFF);
                cmds.push(2.0f32.to_bits());
                cmds.push(1);
                for f in [4.0f32, 60.0, 60.0, 60.0] {
                    cmds.push(f.to_bits());
                }
                // Ringed point
                cmds.push(CMD_POINT_BATCH);
                cmds.push(0xFF00_FF00); // fill green
                cmds.push(0xFFFF_FFFF); // stroke white
                cmds.push(4.0f32.to_bits());
                cmds.push(1.0f32.to_bits());
                cmds.push(1);
                for f in [56.0f32, 10.0] {
                    cmds.push(f.to_bits());
                }
                cmds
            };

            let d3d_cmds = build_cmds(d3d_red, d3d_blue, d3d_mask);
            let sw_cmds = build_cmds(sw_red, sw_blue, sw_mask);
            assert!(d3d.draw_canvas_scene(
                &mut d3d_tgt,
                info.effective_scale,
                w,
                h,
                [1.0, 0.0, 1.0, 0.0],
                &d3d_cmds,
            ));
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

            // Check masked inside-left (20, 20), masked-out right (44, 20), backdrop (2, 2),
            // line center (32, 60), and point center (56, 10).
            for &(px, py) in &[(20usize, 20usize), (44, 20), (2, 2), (32, 60), (56, 10)] {
                let off = (py * (w as usize) + px) * 4;
                for c in 0..4 {
                    let diff = (d3d_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                    assert!(
                        diff <= 3,
                        "step {step} ({w}x{h} s={samples} sc={scale}) pixel ({px},{py}) ch {c} mismatch: d3d11={} sw={}",
                        d3d_px[off + c],
                        sw_px[off + c]
                    );
                }
            }
        }

        // Exercise even-odd FillBatch + clipped TextureQuad (stencil write/test/invert/cover)
        let green_patch = [0u8, 255, 0, 255].repeat(4);
        let d3d_paint = d3d
            .upload_texture(None, 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST)
            .unwrap();
        assert!(d3d.update_texture(d3d_paint, 0, 0, 2, 2, &green_patch, PIXEL_RGBA8_PREMUL));
        let info = d3d.backend.ensure_target(&mut d3d_tgt, 32, 32, 0, 1).unwrap();
        let mut overlay_cmds = Vec::new();
        overlay_cmds.extend_from_slice(&[CMD_FILL_BATCH, 0xFF_FF_00_00, 2]);
        overlay_cmds.push(4);
        for &v in &[4.0f32, 4.0, 28.0, 4.0, 28.0, 28.0, 4.0, 28.0] {
            overlay_cmds.push(v.to_bits());
        }
        overlay_cmds.push(4);
        for &v in &[10.0f32, 10.0, 22.0, 10.0, 22.0, 22.0, 10.0, 22.0] {
            overlay_cmds.push(v.to_bits());
        }
        overlay_cmds.extend_from_slice(&[CMD_TEXTURE_QUAD, d3d_paint, QUAD_FLAG_NEAREST_MAG]);
        overlay_cmds.push(1.0f32.to_bits());
        for &v in &[0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0] {
            overlay_cmds.push(v.to_bits());
        }
        for &v in &[0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0] {
            overlay_cmds.push(v.to_bits());
        }
        overlay_cmds.push(1);
        for &v in &[12.0f32, 12.0, 15.0, 15.0] {
            overlay_cmds.push(v.to_bits());
        }
        assert!(d3d.draw_canvas_scene(
            &mut d3d_tgt,
            info.effective_scale,
            32,
            32,
            [1.0, 0.0, 1.0, 0.0],
            &overlay_cmds,
        ));
        let mut ov_px = vec![0u8; 32 * 32 * 4];
        assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 32, 32, &mut ov_px));
        let ring_px = (6 * 32 + 6) * 4;
        assert_eq!(&ov_px[ring_px..ring_px + 4], &[255, 0, 0, 255]);
        let hole_px = (19 * 32 + 19) * 4;
        assert_eq!(&ov_px[hole_px..hole_px + 4], &[0, 0, 0, 0]);
        let clip_px = (13 * 32 + 13) * 4;
        assert_eq!(&ov_px[clip_px..clip_px + 4], &[0, 255, 0, 255]);

        d3d.free_mesh(1);
        d3d.free_mesh(2);
        d3d.backend.free_texture(d3d_red);
        d3d.backend.free_texture(d3d_blue);
        d3d.backend.free_texture(d3d_mask);
        d3d.backend.free_texture(d3d_paint);
        d3d.backend.destroy_target(d3d_tgt);
        sw.backend.destroy_target(sw_tgt);
        assert_eq!(unsafe { d3d.backend.device_removed_reason() }, 0);
    }

    #[test]
    fn d3d11_shared_host_device_zero_copy_srv_and_msaa_composite() {
        unsafe {
            let (device, context) =
                create_standalone_d3d11_device().expect("create host D3D11 device");

            // Also verify device-only path (`context == 0`) succeeds cleanly.
            let dev_only = D3d11Backend::new(device as u64, 0)
                .expect("D3d11Backend::new(device, 0) must acquire immediate context");
            drop(dev_only);

            let backend = D3d11Backend::new(device as u64, context as u64)
                .expect("D3d11Backend::new(device, context) must share host COM pointers");
            let mut d3d = GpuEngine::new(backend);
            let mut sw = GpuEngine::new(SoftwareBackend::new());

            let red = [200u8, 50, 70, 255].repeat(64);
            let blue = [50u8, 140, 230, 255].repeat(64);
            let d3d_red = d3d
                .upload_texture(Some(&red), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
                .unwrap();
            let d3d_blue = d3d
                .upload_texture(Some(&blue), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
                .unwrap();
            let sw_red = sw
                .upload_texture(Some(&red), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
                .unwrap();
            let sw_blue = sw
                .upload_texture(Some(&blue), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
                .unwrap();

            let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
            let idx = [0u32, 2, 1, 1, 2, 3];
            let pos = [-10.0f32, -10.0, 220.0, -10.0, -10.0, 220.0, 220.0, 220.0];
            assert!(d3d.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));

            let mut d3d_large = d3d.backend.create_target().unwrap();
            let mut d3d_small = d3d.backend.create_target().unwrap();
            let mut sw_small = sw.backend.create_target().unwrap();

            let _ = d3d.backend.ensure_target(&mut d3d_large, 190, 150, 4, 1).unwrap();
            let build_cmds = |t_red: u32, t_blue: u32| {
                let mut cmds = Vec::new();
                push_leaf(&mut cmds, 1, t_red, 0, 0, 1.0, &[]);
                cmds.push(CMD_BEGIN_GROUP);
                cmds.push(10); // Screen
                cmds.push(0);
                cmds.push(0);
                cmds.push(0.75f32.to_bits());
                cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
                cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
                cmds.push(0);
                push_leaf(&mut cmds, 1, t_blue, 0, 0, 1.0, &[]);
                cmds.push(CMD_END_GROUP);
                cmds
            };
            let cmds = build_cmds(d3d_red, d3d_blue);
            assert!(d3d.draw_canvas_scene(
                &mut d3d_large,
                1,
                190,
                150,
                [1.0, 0.0, 1.0, 0.0],
                &cmds,
            ));

            let info = d3d.backend.ensure_target(&mut d3d_small, 113, 97, 4, 1).unwrap();
            assert_ne!(info.native_texture, 0);
            assert_eq!(info.native_format, DXGI_FORMAT_B8G8R8A8_UNORM as i32);

            // Verify zero-copy host compositing: the host `device` can directly create an SRV
            // on the returned `ID3D11Texture2D*` without any copy!
            let create_srv: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const c_void,
                *mut *mut c_void,
            ) -> HRESULT = std::mem::transmute(vtable_slot(device, 7));
            let mut host_srv: *mut c_void = ptr::null_mut();
            let hr = create_srv(device, info.native_texture as *mut c_void, ptr::null(), &mut host_srv);
            assert!(hr >= 0 && !host_srv.is_null(), "host CreateShaderResourceView failed: 0x{:08x}", hr as u32);
            com_release(host_srv);

            let _ = sw.backend.ensure_target(&mut sw_small, 113, 97, 0, info.effective_scale);
            assert!(d3d.draw_canvas_scene(
                &mut d3d_small,
                info.effective_scale,
                113,
                97,
                [1.0, 0.0, 1.0, 0.0],
                &cmds,
            ));
            let sw_cmds = build_cmds(sw_red, sw_blue);
            assert!(sw.draw_canvas_scene(
                &mut sw_small,
                1,
                113,
                97,
                [1.0, 0.0, 1.0, 0.0],
                &sw_cmds,
            ));

            let mut d3d_px = vec![0u8; 113 * 97 * 4];
            let mut sw_px = vec![0u8; 113 * 97 * 4];
            assert!(d3d.backend.read_target_pixels(&mut d3d_small, 113, 97, &mut d3d_px));
            assert!(sw.backend.read_target_pixels(&mut sw_small, 113, 97, &mut sw_px));
            let off = (48 * 113 + 56) * 4;
            for c in 0..4 {
                let diff = (d3d_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                assert!(
                    diff <= 3,
                    "shared MSAA CompositeLayer mismatch ch {c}: d3d11={} sw={}",
                    d3d_px[off + c],
                    sw_px[off + c]
                );
            }

            d3d.backend.destroy_target(d3d_large);
            d3d.backend.destroy_target(d3d_small);
            sw.backend.destroy_target(sw_small);
            drop(d3d);
            com_release(context);
            com_release(device);
        }
    }

    #[test]
    fn d3d11_w3c_blends_and_inverted_mask_match_software() {
        let backend = D3d11Backend::new(0, 0).expect("D3d11Backend::new(0, 0)");
        let mut d3d = GpuEngine::new(backend);
        let mut sw = GpuEngine::new(SoftwareBackend::new());

        let dst_px = [180u8, 110, 60, 210].repeat(16);
        let src_px = [70u8, 190, 230, 180].repeat(16);
        let mask_px = [255u8, 255, 255, 160].repeat(16);

        let d3d_dst = d3d
            .upload_texture(Some(&dst_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let d3d_src = d3d
            .upload_texture(Some(&src_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let d3d_mask = d3d
            .upload_texture(Some(&mask_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let sw_dst = sw
            .upload_texture(Some(&dst_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let sw_src = sw
            .upload_texture(Some(&src_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let sw_mask = sw
            .upload_texture(Some(&mask_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();

        let pos = [0.0f32, 0.0, 16.0, 0.0, 0.0, 16.0, 16.0, 16.0];
        let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
        let idx = [0u32, 2, 1, 1, 2, 3];
        assert!(d3d.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));
        assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));

        let mut d3d_tgt = d3d.backend.create_target().unwrap();
        let mut sw_tgt = sw.backend.create_target().unwrap();
        let _ = d3d.backend.ensure_target(&mut d3d_tgt, 16, 16, 0, 1).unwrap();
        let _ = sw.backend.ensure_target(&mut sw_tgt, 16, 16, 0, 1).unwrap();

        let mut d3d_out = vec![0u8; 16 * 16 * 4];
        let mut sw_out = vec![0u8; 16 * 16 * 4];

        for &(color_mode, alpha_mode) in &[
            (0u32, 0u32),
            (1, 0),
            (2, 0),
            (5, 0),
            (6, 0),
            (7, 0),
            (10, 0),
            (12, 0),
            (13, 0),
            (14, 0),
            (16, 0),
            (17, 0),
            (6, 1),
            (10, 2),
            (12, 3),
            (14, 4),
        ] {
            let build = |td: u32, ts: u32, tm: u32| {
                let mut cmds = Vec::new();
                push_leaf(&mut cmds, 1, td, 0, 0, 1.0, &[]);
                cmds.push(CMD_BEGIN_GROUP);
                cmds.push(color_mode);
                cmds.push(alpha_mode);
                cmds.push(0);
                cmds.push(0.9f32.to_bits());
                cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
                cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
                cmds.push(0);
                push_leaf(&mut cmds, 1, ts, 0, LEAF_FLAG_INVERT_MASK, 1.0, &[(1, tm)]);
                cmds.push(CMD_END_GROUP);
                cmds
            };
            let d_cmds = build(d3d_dst, d3d_src, d3d_mask);
            let s_cmds = build(sw_dst, sw_src, sw_mask);
            assert!(d3d.draw_canvas_scene(&mut d3d_tgt, 1, 16, 16, [1.0, 0.0, 1.0, 0.0], &d_cmds));
            assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 16, 16, [1.0, 0.0, 1.0, 0.0], &s_cmds));
            assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 16, 16, &mut d3d_out));
            assert!(sw.backend.read_target_pixels(&mut sw_tgt, 16, 16, &mut sw_out));
            let off = (8 * 16 + 8) * 4;
            for c in 0..4 {
                let diff = (d3d_out[off + c] as i32 - sw_out[off + c] as i32).abs();
                assert!(
                    diff <= 3,
                    "blend ({color_mode},{alpha_mode}) ch {c} mismatch: d3d11={} sw={}",
                    d3d_out[off + c],
                    sw_out[off + c]
                );
            }
        }

        d3d.backend.destroy_target(d3d_tgt);
        sw.backend.destroy_target(sw_tgt);
    }

    #[test]
    fn d3d11_direct_hw_blends_culling_dynamic_surface_and_partial_clear_match_software() {
        use crate::gpu::{FILTER_BILINEAR, LEAF_FLAG_CULL_BACKFACES, PIXEL_BGRA8_PREMUL};

        let backend = D3d11Backend::new(0, 0).expect("D3d11Backend::new(0, 0)");
        let mut d3d = GpuEngine::new(backend);
        let mut sw = GpuEngine::new(SoftwareBackend::new());

        let base_rgba = [120u8, 80, 160, 255].repeat(16);
        let top_rgba = [80u8, 120, 40, 200].repeat(16);
        // 4x4 checkerboard in BGRA8 premul for DynamicSurface sampling
        let mut surf_bgra = vec![0u8; 4 * 4 * 4];
        for y in 0..4usize {
            for x in 0..4usize {
                let off = (y * 4 + x) * 4;
                if (x + y) % 2 == 0 {
                    surf_bgra[off..off + 4].copy_from_slice(&[20, 200, 240, 255]); // B,G,R,A
                } else {
                    surf_bgra[off..off + 4].copy_from_slice(&[240, 60, 30, 255]);
                }
            }
        }

        let d3d_base = d3d
            .upload_texture(Some(&base_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let d3d_top = d3d
            .upload_texture(Some(&top_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let d3d_surf = d3d
            .upload_texture(Some(&surf_bgra), 4, 4, PIXEL_BGRA8_PREMUL, false, FILTER_BILINEAR)
            .unwrap();

        let sw_base = sw
            .upload_texture(Some(&base_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let sw_top = sw
            .upload_texture(Some(&top_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let sw_surf = sw
            .upload_texture(Some(&surf_bgra), 4, 4, PIXEL_BGRA8_PREMUL, false, FILTER_BILINEAR)
            .unwrap();

        let pos = [0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0];
        let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
        let idx_ccw = [0u32, 2, 1, 1, 2, 3];
        let idx_cw = [0u32, 1, 2, 1, 3, 2];
        assert!(d3d.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx_ccw)));
        assert!(d3d.sync_mesh(2, Some(&pos), Some(&uvs), Some(&idx_cw)));
        assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx_ccw)));
        assert!(sw.sync_mesh(2, Some(&pos), Some(&uvs), Some(&idx_cw)));

        let mut d3d_tgt = d3d.backend.create_target().unwrap();
        let mut sw_tgt = sw.backend.create_target().unwrap();
        let _ = d3d.backend.ensure_target(&mut d3d_tgt, 32, 32, 0, 1).unwrap();
        let _ = sw.backend.ensure_target(&mut sw_tgt, 32, 32, 0, 1).unwrap();

        // Direct hardware CubismAdd (1), CubismMultiply (2), and backface culling on CW mesh
        let build = |tb: u32, tt: u32| {
            let mut cmds = Vec::new();
            push_leaf(&mut cmds, 1, tb, 0, 0, 1.0, &[]);
            push_leaf(&mut cmds, 1, tt, 1, 0, 0.8, &[]); // CubismAdd
            push_leaf(&mut cmds, 1, tt, 2, 0, 0.7, &[]); // CubismMultiply
            push_leaf(&mut cmds, 2, tt, 0, LEAF_FLAG_CULL_BACKFACES, 1.0, &[]); // culled
            cmds
        };
        let d_cmds = build(d3d_base, d3d_top);
        let s_cmds = build(sw_base, sw_top);
        assert!(d3d.draw_canvas_scene(&mut d3d_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &d_cmds));
        assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &s_cmds));

        let mut d3d_px = vec![0u8; 32 * 32 * 4];
        let mut sw_px = vec![0u8; 32 * 32 * 4];
        assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 32, 32, &mut d3d_px));
        assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));
        let off = (16 * 32 + 16) * 4;
        for c in 0..4 {
            let diff = (d3d_px[off + c] as i32 - sw_px[off + c] as i32).abs();
            assert!(diff <= 3, "hw blend/cull ch {c} mismatch: d3d11={} sw={}", d3d_px[off + c], sw_px[off + c]);
        }

        // Direct LowOp test: DynamicSurface with homography + flip_y + partial scissor BeginPass clear
        let scratch = FrameScratch::default();
        let make_ops = |t_base: u32, t_surf: u32| {
            vec![
                LowOp::BeginPass {
                    pass: PassTarget::Root,
                    clear_color: Some([0, 0, 32, 32]),
                    clear_stencil: true,
                },
                LowOp::DrawTriangles {
                    source: TriSource::CachedMesh(1),
                    transform: [1.0, 0.0, 1.0, 0.0],
                    texture_id: t_base,
                    shader: MeshShaderMode::DynamicSurface {
                        surface_tex: t_surf as u64,
                        homography_inv: [1.0 / 32.0, 0.0, 0.0, 0.0, 1.0 / 32.0, 0.0, 0.0, 0.0, 1.0],
                        flip_y: true,
                    },
                    blend: HwBlend::SourceOver,
                    multiply: [1.0, 1.0, 1.0],
                    screen: [0.0, 0.0, 0.0],
                    opacity: 1.0,
                    mask: MaskSampling::None,
                    cull: CullMode::None,
                    nearest_mag: false,
                    stencil: StencilMode::Disabled,
                    color_write: true,
                    scissor: [0, 0, 32, 32],
                },
                // Scissored partial clear in the center [8..24, 8..24] must leave borders intact!
                LowOp::BeginPass {
                    pass: PassTarget::Root,
                    clear_color: Some([8, 8, 16, 16]),
                    clear_stencil: false,
                },
            ]
        };
        let d_ops = make_ops(d3d_base, d3d_surf);
        let s_ops = make_ops(sw_base, sw_surf);
        assert!(d3d.backend.execute_frame(&mut d3d_tgt, 32, 32, &scratch, &d_ops));
        assert!(sw.backend.execute_frame(&mut sw_tgt, 32, 32, &scratch, &s_ops));
        assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 32, 32, &mut d3d_px));
        assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));

        // Center (16, 16) was cleared by partial scissor clear -> [0, 0, 0, 0]
        let center_off = (16 * 32 + 16) * 4;
        assert_eq!(&d3d_px[center_off..center_off + 4], &[0, 0, 0, 0]);
        assert_eq!(&sw_px[center_off..center_off + 4], &[0, 0, 0, 0]);
        // Border (4, 4) and (28, 4) must still have DynamicSurface pixels matching software!
        for &(px, py) in &[(4usize, 4usize), (28, 4), (4, 28)] {
            let p_off = (py * 32 + px) * 4;
            assert!(d3d_px[p_off + 3] > 200, "border ({px},{py}) should not be cleared");
            for c in 0..4 {
                let diff = (d3d_px[p_off + c] as i32 - sw_px[p_off + c] as i32).abs();
                assert!(
                    diff <= 4,
                    "DynamicSurface border ({px},{py}) ch {c} mismatch: d3d11={} sw={}",
                    d3d_px[p_off + c],
                    sw_px[p_off + c]
                );
            }
        }

        d3d.backend.destroy_target(d3d_tgt);
        sw.backend.destroy_target(sw_tgt);
    }
}
