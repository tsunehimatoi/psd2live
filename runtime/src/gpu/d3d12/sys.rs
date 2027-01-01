//! Direct3D 12 and DXGI COM structs, constants, GUIDs, Win32 bindings, and vtable helpers.
//!
//! Contains the zero-dependency ABI definitions shared across the D3D12 backend submodules.

use std::ffi::{c_char, c_void};
use std::ptr;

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

#[cfg(all(test, feature = "gpu-software"))]
pub(super) const IID_ID3D12_DEVICE: GUID = GUID {
    data1: 0x1898_19f1,
    data2: 0x1db6,
    data3: 0x4b57,
    data4: [0xbe, 0x54, 0x18, 0x21, 0x33, 0x9b, 0x85, 0xf7],
};
#[cfg(all(test, feature = "gpu-software"))]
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
pub(super) const IID_IDXGIFACTORY4: GUID = GUID {
    data1: 0x1bc6_ea02,
    data2: 0xef36,
    data3: 0x464f,
    data4: [0xbf, 0x0c, 0x21, 0xca, 0x39, 0xe5, 0x16, 0x8a],
};
pub(super) const IID_IDXGIADAPTER1: GUID = GUID {
    data1: 0x2903_8f61,
    data2: 0x3839,
    data3: 0x4626,
    data4: [0x91, 0xfd, 0x08, 0x68, 0x79, 0x01, 0x1a, 0x05],
};

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(super) struct LUID {
    pub(super) LowPart: u32,
    pub(super) HighPart: i32,
}

#[repr(C)]
pub(super) struct DXGI_ADAPTER_DESC1 {
    pub(super) Description: [u16; 128],
    pub(super) VendorId: u32,
    pub(super) DeviceId: u32,
    pub(super) SubSysId: u32,
    pub(super) Revision: u32,
    pub(super) DedicatedVideoMemory: usize,
    pub(super) DedicatedSystemMemory: usize,
    pub(super) SharedSystemMemory: usize,
    pub(super) AdapterLuid: LUID,
    pub(super) Flags: u32,
}

#[cfg(not(p2l_precompiled_d3d12_shaders))]
pub(super) const LOAD_LIBRARY_SEARCH_SYSTEM32: u32 = 0x0000_0800;

#[link(name = "kernel32", kind = "dylib")]
extern "system" {
    #[cfg(not(p2l_precompiled_d3d12_shaders))]
    pub(super) fn LoadLibraryExA(lpLibFileName: *const c_char, hFile: *mut c_void, dwFlags: u32) -> *mut c_void;
    #[cfg(not(p2l_precompiled_d3d12_shaders))]
    pub(super) fn GetProcAddress(hModule: *mut c_void, lpProcName: *const c_char) -> *mut c_void;
    #[cfg(not(p2l_precompiled_d3d12_shaders))]
    pub(super) fn FreeLibrary(hLibModule: *mut c_void) -> BOOL;
    pub(super) fn CreateEventA(
        lpEventAttributes: *mut c_void,
        bManualReset: BOOL,
        bInitialState: BOOL,
        lpName: *const c_char,
    ) -> *mut c_void;
    pub(super) fn WaitForSingleObject(hHandle: *mut c_void, dwMilliseconds: u32) -> u32;
    pub(super) fn CloseHandle(hObject: *mut c_void) -> BOOL;
}

#[link(name = "dxgi", kind = "dylib")]
extern "system" {
    pub(super) fn CreateDXGIFactory1(riid: *const GUID, ppFactory: *mut *mut c_void) -> HRESULT;
}

#[link(name = "d3d12", kind = "dylib")]
extern "system" {
    pub(super) fn D3D12SerializeRootSignature(
        pRootSignature: *const D3D12_ROOT_SIGNATURE_DESC,
        Version: u32,
        ppBlob: *mut *mut c_void,
        ppErrorBlob: *mut *mut c_void,
    ) -> HRESULT;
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

// D3D12 constants & structs
pub(super) const DXGI_FORMAT_UNKNOWN: u32 = 0;
pub(super) const DXGI_FORMAT_R32G32_FLOAT: u32 = 16;
pub(super) const DXGI_FORMAT_R8G8B8A8_UNORM: u32 = 28;
pub(super) const DXGI_FORMAT_R32_UINT: u32 = 42;
pub(super) const DXGI_FORMAT_D24_UNORM_S8_UINT: u32 = 45;
pub(super) const DXGI_FORMAT_B8G8R8A8_UNORM: u32 = 87;

pub(super) const D3D12_COMMAND_LIST_TYPE_DIRECT: u32 = 0;

pub(super) const D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV: u32 = 0;
pub(super) const D3D12_DESCRIPTOR_HEAP_TYPE_SAMPLER: u32 = 1;
pub(super) const D3D12_DESCRIPTOR_HEAP_TYPE_RTV: u32 = 2;
pub(super) const D3D12_DESCRIPTOR_HEAP_TYPE_DSV: u32 = 3;

pub(super) const D3D12_DESCRIPTOR_HEAP_FLAG_NONE: u32 = 0;
pub(super) const D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE: u32 = 1;

pub(super) const D3D12_HEAP_TYPE_DEFAULT: u32 = 1;
pub(super) const D3D12_HEAP_TYPE_UPLOAD: u32 = 2;
pub(super) const D3D12_HEAP_TYPE_READBACK: u32 = 3;

pub(super) const D3D12_RESOURCE_DIMENSION_BUFFER: u32 = 1;
pub(super) const D3D12_RESOURCE_DIMENSION_TEXTURE2D: u32 = 3;

pub(super) const D3D12_TEXTURE_LAYOUT_UNKNOWN: u32 = 0;
pub(super) const D3D12_TEXTURE_LAYOUT_ROW_MAJOR: u32 = 1;

pub(super) const D3D12_RESOURCE_FLAG_NONE: u32 = 0;
pub(super) const D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET: u32 = 0x1;
pub(super) const D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL: u32 = 0x2;
pub(super) const D3D12_RESOURCE_FLAG_ALLOW_SIMULTANEOUS_ACCESS: u32 = 0x20;

pub(super) const D3D12_RESOURCE_STATE_COMMON: u32 = 0;
pub(super) const D3D12_RESOURCE_STATE_GENERIC_READ: u32 = 0x1 | 0x2 | 0x40 | 0x80 | 0x200 | 0x800;
pub(super) const D3D12_RESOURCE_STATE_RENDER_TARGET: u32 = 0x4;
pub(super) const D3D12_RESOURCE_STATE_DEPTH_WRITE: u32 = 0x10;
pub(super) const D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE: u32 = 0x80;
pub(super) const D3D12_RESOURCE_STATE_COPY_DEST: u32 = 0x400;
pub(super) const D3D12_RESOURCE_STATE_COPY_SOURCE: u32 = 0x800;
pub(super) const D3D12_RESOURCE_STATE_RESOLVE_DEST: u32 = 0x1000;
pub(super) const D3D12_RESOURCE_STATE_RESOLVE_SOURCE: u32 = 0x2000;

pub(super) const D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST: u32 = 4;

pub(super) const D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE: u32 = 3;

pub(super) const D3D12_CLEAR_FLAG_STENCIL: u32 = 0x2;

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(super) struct D3D12_CPU_DESCRIPTOR_HANDLE {
    pub(super) ptr: usize,
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(super) struct D3D12_GPU_DESCRIPTOR_HANDLE {
    pub(super) ptr: u64,
}

#[repr(C)]
pub(super) struct D3D12_DESCRIPTOR_HEAP_DESC {
    pub(super) Type: u32,
    pub(super) NumDescriptors: u32,
    pub(super) Flags: u32,
    pub(super) NodeMask: u32,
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
pub(super) struct DXGI_SAMPLE_DESC {
    pub(super) Count: u32,
    pub(super) Quality: u32,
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
pub(super) union D3D12_CLEAR_VALUE_UNION {
    pub(super) Color: [f32; 4],
    pub(super) DepthStencil: D3D12_DEPTH_STENCIL_VALUE,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_DEPTH_STENCIL_VALUE {
    pub(super) Depth: f32,
    pub(super) Stencil: u8,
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
    pub(super) Type: u32, // 0 = Transition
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
pub(super) struct D3D12_BOX {
    pub(super) left: u32,
    pub(super) top: u32,
    pub(super) front: u32,
    pub(super) right: u32,
    pub(super) bottom: u32,
    pub(super) back: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_SUBRESOURCE_FOOTPRINT {
    pub(super) Format: u32,
    pub(super) Width: u32,
    pub(super) Height: u32,
    pub(super) Depth: u32,
    pub(super) RowPitch: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_PLACED_SUBRESOURCE_FOOTPRINT {
    pub(super) Offset: u64,
    pub(super) Footprint: D3D12_SUBRESOURCE_FOOTPRINT,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) union D3D12_TEXTURE_COPY_LOCATION_UNION {
    pub(super) PlacedFootprint: D3D12_PLACED_SUBRESOURCE_FOOTPRINT,
    pub(super) SubresourceIndex: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_TEXTURE_COPY_LOCATION {
    pub(super) pResource: *mut c_void,
    pub(super) Type: u32, // 0 = SubresourceIndex, 1 = PlacedFootprint
    pub(super) u: D3D12_TEXTURE_COPY_LOCATION_UNION,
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
pub(super) struct D3D12_DESCRIPTOR_RANGE {
    pub(super) RangeType: u32, // 0 = SRV, 3 = Sampler
    pub(super) NumDescriptors: u32,
    pub(super) BaseShaderRegister: u32,
    pub(super) RegisterSpace: u32,
    pub(super) OffsetInDescriptorsFromTableStart: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_ROOT_DESCRIPTOR_TABLE {
    pub(super) NumDescriptorRanges: u32,
    pub(super) pDescriptorRanges: *const D3D12_DESCRIPTOR_RANGE,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_ROOT_DESCRIPTOR {
    pub(super) ShaderRegister: u32,
    pub(super) RegisterSpace: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) union D3D12_ROOT_PARAMETER_UNION {
    pub(super) DescriptorTable: D3D12_ROOT_DESCRIPTOR_TABLE,
    pub(super) Descriptor: D3D12_ROOT_DESCRIPTOR,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_ROOT_PARAMETER {
    pub(super) ParameterType: u32, // 0 = DescriptorTable, 2 = CBV
    pub(super) u: D3D12_ROOT_PARAMETER_UNION,
    pub(super) ShaderVisibility: u32, // 0 = All, 5 = Pixel
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_STATIC_SAMPLER_DESC {
    pub(super) Filter: u32,
    pub(super) AddressU: u32,
    pub(super) AddressV: u32,
    pub(super) AddressW: u32,
    pub(super) MipLODBias: f32,
    pub(super) MaxAnisotropy: u32,
    pub(super) ComparisonFunc: u32,
    pub(super) BorderColor: u32,
    pub(super) MinLOD: f32,
    pub(super) MaxLOD: f32,
    pub(super) ShaderRegister: u32,
    pub(super) RegisterSpace: u32,
    pub(super) ShaderVisibility: u32,
}

#[repr(C)]
pub(super) struct D3D12_ROOT_SIGNATURE_DESC {
    pub(super) NumParameters: u32,
    pub(super) pParameters: *const D3D12_ROOT_PARAMETER,
    pub(super) NumStaticSamplers: u32,
    pub(super) pStaticSamplers: *const D3D12_STATIC_SAMPLER_DESC,
    pub(super) Flags: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_SAMPLER_DESC {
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
pub(super) struct D3D12_TEX2D_SRV {
    pub(super) MostDetailedMip: u32,
    pub(super) MipLevels: u32,
    pub(super) PlaneSlice: u32,
    pub(super) ResourceMinLODClamp: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) union D3D12_SHADER_RESOURCE_VIEW_DESC_UNION {
    pub(super) Tex2D: D3D12_TEX2D_SRV,
    // Matches C++ union alignment (8 bytes from D3D12_BUFFER_SRV::FirstElement) and size (24 bytes).
    pub(super) _pad_align8_size24: [u64; 3],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_SHADER_RESOURCE_VIEW_DESC {
    pub(super) Format: u32,
    pub(super) ViewDimension: u32, // 4 = TEXTURE2D
    pub(super) Shader4ComponentMapping: u32, // 5768 = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING
    pub(super) u: D3D12_SHADER_RESOURCE_VIEW_DESC_UNION,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_SHADER_BYTECODE {
    pub(super) pShaderBytecode: *const c_void,
    pub(super) BytecodeLength: usize,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_RENDER_TARGET_BLEND_DESC {
    pub(super) BlendEnable: BOOL,
    pub(super) LogicOpEnable: BOOL,
    pub(super) SrcBlend: u32,
    pub(super) DestBlend: u32,
    pub(super) BlendOp: u32,
    pub(super) SrcBlendAlpha: u32,
    pub(super) DestBlendAlpha: u32,
    pub(super) BlendOpAlpha: u32,
    pub(super) LogicOp: u32,
    pub(super) RenderTargetWriteMask: u8,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_BLEND_DESC {
    pub(super) AlphaToCoverageEnable: BOOL,
    pub(super) IndependentBlendEnable: BOOL,
    pub(super) RenderTarget: [D3D12_RENDER_TARGET_BLEND_DESC; 8],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_RASTERIZER_DESC {
    pub(super) FillMode: u32,
    pub(super) CullMode: u32,
    pub(super) FrontCounterClockwise: BOOL,
    pub(super) DepthBias: i32,
    pub(super) DepthBiasClamp: f32,
    pub(super) SlopeScaledDepthBias: f32,
    pub(super) DepthClipEnable: BOOL,
    pub(super) MultisampleEnable: BOOL,
    pub(super) AntialiasedLineEnable: BOOL,
    pub(super) ForcedSampleCount: u32,
    pub(super) ConservativeRaster: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_DEPTH_STENCILOP_DESC {
    pub(super) StencilFailOp: u32,
    pub(super) StencilDepthFailOp: u32,
    pub(super) StencilPassOp: u32,
    pub(super) StencilFunc: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_DEPTH_STENCIL_DESC {
    pub(super) DepthEnable: BOOL,
    pub(super) DepthWriteMask: u32,
    pub(super) DepthFunc: u32,
    pub(super) StencilEnable: BOOL,
    pub(super) StencilReadMask: u8,
    pub(super) StencilWriteMask: u8,
    pub(super) FrontFace: D3D12_DEPTH_STENCILOP_DESC,
    pub(super) BackFace: D3D12_DEPTH_STENCILOP_DESC,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_INPUT_ELEMENT_DESC {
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
pub(super) struct D3D12_INPUT_LAYOUT_DESC {
    pub(super) pInputElementDescs: *const D3D12_INPUT_ELEMENT_DESC,
    pub(super) NumElements: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_STREAM_OUTPUT_DESC {
    pub(super) pSODeclaration: *const c_void,
    pub(super) NumEntries: u32,
    pub(super) pBufferStrides: *const u32,
    pub(super) NumStrides: u32,
    pub(super) RasterizedStream: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct D3D12_CACHED_PIPELINE_STATE {
    pub(super) pCachedBlob: *const c_void,
    pub(super) CachedBlobSizeInBytes: usize,
}

#[repr(C)]
pub(super) struct D3D12_GRAPHICS_PIPELINE_STATE_DESC {
    pub(super) pRootSignature: *mut c_void,
    pub(super) VS: D3D12_SHADER_BYTECODE,
    pub(super) PS: D3D12_SHADER_BYTECODE,
    pub(super) DS: D3D12_SHADER_BYTECODE,
    pub(super) HS: D3D12_SHADER_BYTECODE,
    pub(super) GS: D3D12_SHADER_BYTECODE,
    pub(super) StreamOutput: D3D12_STREAM_OUTPUT_DESC,
    pub(super) BlendState: D3D12_BLEND_DESC,
    pub(super) SampleMask: u32,
    pub(super) RasterizerState: D3D12_RASTERIZER_DESC,
    pub(super) DepthStencilState: D3D12_DEPTH_STENCIL_DESC,
    pub(super) InputLayout: D3D12_INPUT_LAYOUT_DESC,
    pub(super) IBStripCutValue: u32,
    pub(super) PrimitiveTopologyType: u32,
    pub(super) NumRenderTargets: u32,
    pub(super) RTVFormats: [u32; 8],
    pub(super) DSVFormat: u32,
    pub(super) SampleDesc: DXGI_SAMPLE_DESC,
    pub(super) NodeMask: u32,
    pub(super) CachedPSO: D3D12_CACHED_PIPELINE_STATE,
    pub(super) Flags: u32,
}

#[repr(C)]
pub(super) struct D3D12_FEATURE_DATA_MULTISAMPLE_QUALITY_LEVELS {
    pub(super) Format: u32,
    pub(super) SampleCount: u32,
    pub(super) Flags: u32,
    pub(super) NumQualityLevels: u32,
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

#[cfg(not(p2l_precompiled_d3d12_shaders))]
pub(super) const HLSL_SOURCE: &str = include_str!("../p2l_d3d12.hlsl");

// Thin COM wrappers for our D3D12 vtables
pub(super) unsafe fn heap_cpu_start(heap: *mut c_void) -> D3D12_CPU_DESCRIPTOR_HANDLE {
    let mut out = D3D12_CPU_DESCRIPTOR_HANDLE { ptr: 0 };
    let f: unsafe extern "system" fn(
        *mut c_void,
        *mut D3D12_CPU_DESCRIPTOR_HANDLE,
    ) -> *mut D3D12_CPU_DESCRIPTOR_HANDLE = std::mem::transmute(vtable_slot(heap, 9));
    f(heap, &mut out);
    out
}

pub(super) unsafe fn heap_gpu_start(heap: *mut c_void) -> D3D12_GPU_DESCRIPTOR_HANDLE {
    let mut out = D3D12_GPU_DESCRIPTOR_HANDLE { ptr: 0 };
    let f: unsafe extern "system" fn(
        *mut c_void,
        *mut D3D12_GPU_DESCRIPTOR_HANDLE,
    ) -> *mut D3D12_GPU_DESCRIPTOR_HANDLE = std::mem::transmute(vtable_slot(heap, 10));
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

pub(super) unsafe fn blob_bytes(blob: *mut c_void) -> (*const c_void, usize) {
    let ptr_f: unsafe extern "system" fn(*mut c_void) -> *mut c_void =
        std::mem::transmute(vtable_slot(blob, 3));
    let len_f: unsafe extern "system" fn(*mut c_void) -> usize =
        std::mem::transmute(vtable_slot(blob, 4));
    (ptr_f(blob) as *const c_void, len_f(blob))
}

