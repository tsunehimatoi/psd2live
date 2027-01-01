//! Direct3D 12 struct layouts, shader compilation, root signature creation,
//! descriptor heaps, upload/buffer helpers, and graphics PSO construction.

use super::{
    com_release, vtable_slot, BOOL, DXGI_SAMPLE_DESC, GUID, HRESULT, IID_ID3D12_DESCRIPTOR_HEAP,
    IID_ID3D12_PIPELINE_STATE, IID_ID3D12_RESOURCE, IID_ID3D12_ROOT_SIGNATURE,
};
#[cfg(not(p2l_precompiled_d3d12_shaders))]
use std::ffi::CStr;
use std::ffi::{c_char, c_void};
use std::ptr;

#[cfg(not(p2l_precompiled_d3d12_shaders))]
const LOAD_LIBRARY_SEARCH_SYSTEM32: u32 = 0x0000_0800;

#[cfg(not(p2l_precompiled_d3d12_shaders))]
#[link(name = "kernel32", kind = "dylib")]
extern "system" {
    fn LoadLibraryExA(lpLibFileName: *const c_char, hFile: *mut c_void, dwFlags: u32) -> *mut c_void;
    fn GetProcAddress(hModule: *mut c_void, lpProcName: *const c_char) -> *mut c_void;
    fn FreeLibrary(hLibModule: *mut c_void) -> BOOL;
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

pub(super) const DXGI_FORMAT_UNKNOWN: u32 = 0;
pub(super) const DXGI_FORMAT_R32G32B32A32_FLOAT: u32 = 2;
pub(super) const DXGI_FORMAT_R32G32_FLOAT: u32 = 16;
pub(super) const DXGI_FORMAT_R32_UINT: u32 = 42;
pub(super) const DXGI_FORMAT_D24_UNORM_S8_UINT: u32 = 45;

pub(super) const D3D12_DESCRIPTOR_HEAP_TYPE_RTV: u32 = 2;
pub(super) const D3D12_DESCRIPTOR_HEAP_TYPE_DSV: u32 = 3;
pub(super) const D3D12_DESCRIPTOR_HEAP_FLAG_NONE: u32 = 0;

pub(super) const D3D12_HEAP_TYPE_DEFAULT: u32 = 1;
pub(super) const D3D12_HEAP_TYPE_UPLOAD: u32 = 2;
#[cfg(test)]
pub(super) const D3D12_HEAP_TYPE_READBACK: u32 = 3;

pub(super) const D3D12_RESOURCE_DIMENSION_BUFFER: u32 = 1;
pub(super) const D3D12_RESOURCE_DIMENSION_TEXTURE2D: u32 = 3;

pub(super) const D3D12_TEXTURE_LAYOUT_UNKNOWN: u32 = 0;
pub(super) const D3D12_TEXTURE_LAYOUT_ROW_MAJOR: u32 = 1;

pub(super) const D3D12_RESOURCE_FLAG_NONE: u32 = 0;
#[cfg(test)]
pub(super) const D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET: u32 = 0x1;
pub(super) const D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL: u32 = 0x2;

pub(super) const D3D12_RESOURCE_STATE_GENERIC_READ: u32 = 0x1 | 0x2 | 0x40 | 0x80 | 0x200 | 0x800;
pub(super) const D3D12_RESOURCE_STATE_RENDER_TARGET: u32 = 0x4;
pub(super) const D3D12_RESOURCE_STATE_DEPTH_WRITE: u32 = 0x10;
#[cfg(test)]
pub(super) const D3D12_RESOURCE_STATE_COPY_DEST: u32 = 0x400;
#[cfg(test)]
pub(super) const D3D12_RESOURCE_STATE_COPY_SOURCE: u32 = 0x800;

pub(super) const D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST: u32 = 4;
pub(super) const D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP: u32 = 5;
pub(super) const D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE: u32 = 3;
pub(super) const D3D12_CLEAR_FLAG_STENCIL: u32 = 0x2;

pub(super) const RTV_RING_SLOTS: u32 = 16;
pub(super) const MAX_DSVS: u32 = 64;
pub(super) const MAX_CACHED_STENCILS: usize = 8;
pub(super) const MAX_FRAMES_IN_FLIGHT: usize = 3;

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(super) struct D3D12_CPU_DESCRIPTOR_HANDLE {
    pub(super) ptr: usize,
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
pub(super) struct D3D12_HEAP_PROPERTIES {
    pub(super) Type: u32,
    pub(super) CPUPageProperty: u32,
    pub(super) MemoryPoolPreference: u32,
    pub(super) CreationNodeMask: u32,
    pub(super) VisibleNodeMask: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_RESOURCE_DESC {
    pub(super) Dimension: u32,
    pub(super) Alignment: u64,
    pub(super) Width: u64,
    pub(super) Height: u32,
    pub(super) DepthOrArraySize: u16,
    pub(super) MipLevels: u16,
    pub(super) Format: u32,
    pub(super) SampleDesc: DXGI_SAMPLE_DESC,
    pub(super) Layout: u32,
    pub(super) Flags: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_DEPTH_STENCIL_VALUE {
    pub(super) Depth: f32,
    pub(super) Stencil: u8,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) union D3D12_CLEAR_VALUE_UNION {
    pub(super) Color: [f32; 4],
    pub(super) DepthStencil: D3D12_DEPTH_STENCIL_VALUE,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_CLEAR_VALUE {
    pub(super) Format: u32,
    pub(super) Value: D3D12_CLEAR_VALUE_UNION,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_RESOURCE_TRANSITION_BARRIER {
    pub(super) pResource: *mut c_void,
    pub(super) Subresource: u32,
    pub(super) StateBefore: u32,
    pub(super) StateAfter: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_RESOURCE_BARRIER {
    pub(super) Type: u32,
    pub(super) Flags: u32,
    pub(super) Transition: D3D12_RESOURCE_TRANSITION_BARRIER,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_VIEWPORT {
    pub(super) TopLeftX: f32,
    pub(super) TopLeftY: f32,
    pub(super) Width: f32,
    pub(super) Height: f32,
    pub(super) MinDepth: f32,
    pub(super) MaxDepth: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_RECT {
    pub(super) left: i32,
    pub(super) top: i32,
    pub(super) right: i32,
    pub(super) bottom: i32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_VERTEX_BUFFER_VIEW {
    pub(super) BufferLocation: u64,
    pub(super) SizeInBytes: u32,
    pub(super) StrideInBytes: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_INDEX_BUFFER_VIEW {
    pub(super) BufferLocation: u64,
    pub(super) SizeInBytes: u32,
    pub(super) Format: u32,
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
pub(super) struct SolidUniforms {
    pub(super) transform: [f32; 4],
    pub(super) target_size: [f32; 2],
    pub(super) _pad0: [f32; 2],
    pub(super) solid_rgba: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct LineUniforms {
    pub(super) transform: [f32; 4],
    pub(super) target_size: [f32; 2],
    pub(super) width_px: f32,
    pub(super) once_flag: f32,
    pub(super) color_premul: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct PointUniforms {
    pub(super) transform: [f32; 4],
    pub(super) target_size: [f32; 2],
    pub(super) radius_px: f32,
    pub(super) ring_px: f32,
    pub(super) fill_premul: [f32; 4],
    pub(super) stroke_premul: [f32; 4],
    pub(super) once_flag: f32,
    pub(super) _pad: [f32; 3],
}

#[cfg(not(p2l_precompiled_d3d12_shaders))]
const HLSL_SOURCE: &str = include_str!("../overlay_d3d12.hlsl");

pub(super) struct OverlayShaders {
    vs_solid: Vec<u8>,
    ps_solid: Vec<u8>,
    vs_line: Vec<u8>,
    ps_line: Vec<u8>,
    vs_point: Vec<u8>,
    ps_point: Vec<u8>,
}

pub(super) struct UploadPage {
    pub(super) resource: *mut c_void,
    pub(super) cpu_ptr: *mut u8,
    pub(super) gpu_va: u64,
    pub(super) cap: usize,
    pub(super) used: usize,
    pub(super) fence_val: u64,
}

pub(super) struct CachedDsv {
    pub(super) ds_res: *mut c_void,
    pub(super) dsv_slot: u32,
    pub(super) last_used: u64,
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub(super) struct PsoKey {
    pub(super) program: u8,     // 0=solid, 1=line, 2=point
    pub(super) rtv_format: u32, // DXGI_FORMAT
    pub(super) stencil: u8,     // 0=disabled, 1=invert_eo, 2=cover_eo, 3=once
    pub(super) color_write: bool,
}

pub(super) unsafe fn heap_cpu_start(heap: *mut c_void) -> D3D12_CPU_DESCRIPTOR_HANDLE {
    let mut out = D3D12_CPU_DESCRIPTOR_HANDLE { ptr: 0 };
    let f: unsafe extern "system" fn(
        *mut c_void,
        *mut D3D12_CPU_DESCRIPTOR_HANDLE,
    ) -> *mut D3D12_CPU_DESCRIPTOR_HANDLE = std::mem::transmute(vtable_slot(heap, 9));
    f(heap, &mut out);
    out
}

pub(super) unsafe fn res_map(res: *mut c_void) -> Option<*mut u8> {
    let f: unsafe extern "system" fn(*mut c_void, u32, *const c_void, *mut *mut c_void) -> HRESULT =
        std::mem::transmute(vtable_slot(res, 8));
    let mut ptr_out: *mut c_void = ptr::null_mut();
    if f(res, 0, ptr::null(), &mut ptr_out) == 0 && !ptr_out.is_null() {
        Some(ptr_out as *mut u8)
    } else {
        None
    }
}

pub(super) unsafe fn res_unmap(res: *mut c_void) {
    let f: unsafe extern "system" fn(*mut c_void, u32, *const c_void) =
        std::mem::transmute(vtable_slot(res, 9));
    f(res, 0, ptr::null());
}

pub(super) unsafe fn res_gpu_va(res: *mut c_void) -> u64 {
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

pub(super) unsafe fn compile_overlay_shaders() -> Result<OverlayShaders, String> {
    #[cfg(p2l_precompiled_d3d12_shaders)]
    {
        Ok(OverlayShaders {
            vs_solid: include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_solid_vs.dxbc")).to_vec(),
            ps_solid: include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_solid_fs.dxbc")).to_vec(),
            vs_line: include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_line_vs.dxbc")).to_vec(),
            ps_line: include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_line_fs.dxbc")).to_vec(),
            vs_point: include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_point_vs.dxbc")).to_vec(),
            ps_point: include_bytes!(concat!(env!("OUT_DIR"), "/p2l_ov_point_fs.dxbc")).to_vec(),
        })
    }

    #[cfg(not(p2l_precompiled_d3d12_shaders))]
    {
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
        Ok(OverlayShaders {
            vs_solid: compile_hlsl(c"p2l_ov_solid_vs", c"vs_5_0")?,
            ps_solid: compile_hlsl(c"p2l_ov_solid_fs", c"ps_5_0")?,
            vs_line: compile_hlsl(c"p2l_ov_line_vs", c"vs_5_0")?,
            ps_line: compile_hlsl(c"p2l_ov_line_fs", c"ps_5_0")?,
            vs_point: compile_hlsl(c"p2l_ov_point_vs", c"vs_5_0")?,
            ps_point: compile_hlsl(c"p2l_ov_point_fs", c"ps_5_0")?,
        })
    }
}

pub(super) unsafe fn create_overlay_root_signature(device: *mut c_void) -> Result<*mut c_void, String> {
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
    Ok(root_sig)
}

pub(super) unsafe fn create_descriptor_heap(
    device: *mut c_void,
    ty: u32,
    num: u32,
) -> Result<*mut c_void, String> {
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
        Ok(h)
    }
}

pub(super) unsafe fn create_committed_buffer(
    device: *mut c_void,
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
    ) -> HRESULT = std::mem::transmute(vtable_slot(device, 27));
    let mut out: *mut c_void = ptr::null_mut();
    if create_res(
        device,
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

pub(super) unsafe fn create_graphics_pso(
    device: *mut c_void,
    root_sig: *mut c_void,
    shaders: &OverlayShaders,
    key: PsoKey,
) -> Option<*mut c_void> {
    let (vs, ps) = match key.program {
        0 => (&shaders.vs_solid, &shaders.ps_solid),
        1 => (&shaders.vs_line, &shaders.ps_line),
        _ => (&shaders.vs_point, &shaders.ps_point),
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
        pRootSignature: root_sig,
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
    ) -> HRESULT = std::mem::transmute(vtable_slot(device, 10));
    let mut pso: *mut c_void = ptr::null_mut();
    if create_pso(device, &desc, &IID_ID3D12_PIPELINE_STATE, &mut pso) == 0 && !pso.is_null() {
        Some(pso)
    } else {
        None
    }
}
