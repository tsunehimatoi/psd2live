//! Native cross-platform Vulkan 1.1+ `GpuBackend` (`P2L_GPU_BACKEND_VULKAN`) with zero
//! external runtime crate dependencies, precompiled SPIR-V shaders, dynamic platform loader
//! discovery (Windows / Linux / Android / HarmonyOS NEXT / macOS-MoltenVK), and optional
//! host `VkInstance`/`VkDevice`/`VkQueue` zero-copy sharing.

#![cfg(not(target_arch = "wasm32"))]
#![allow(non_snake_case, non_camel_case_types, clippy::too_many_arguments)]

use super::{
    CullMode, FrameScratch, GpuBackend, HwBlend, LowOp, MaskSampling, MeshShaderMode, MipLevel,
    PassTarget, StencilMode, TargetInfo, TriSource, BACKEND_VULKAN, FILTER_ANISO_16X,
    FILTER_ANISO_4X, FILTER_ANISO_8X, FILTER_NEAREST, FILTER_TRILINEAR,
};
use std::collections::{HashMap, VecDeque};
use std::ffi::{c_char, c_void, CStr, CString};
use std::ptr;

/// Public C ABI initialization descriptor for `p2l_gpu_create_vulkan`.
///
/// When `device != 0 && physical_device != 0 && graphics_queue != 0`, `VulkanBackend` borrows
/// the host's Vulkan objects for zero-copy sharing and will NOT destroy them on drop.
/// Otherwise `VulkanBackend` loads the system Vulkan loader and creates a standalone Vulkan 1.1
/// instance, device, and graphics queue.
#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct VulkanInit {
    pub struct_size: u32,
    pub graphics_queue_family: u32,
    pub instance: u64,
    pub physical_device: u64,
    pub device: u64,
    pub graphics_queue: u64,
    pub get_instance_proc_addr: *const c_void,
}

// --- Embedded precompiled SPIR-V 1.0 binaries (compiled offline from `p2l_vulkan.wgsl`) ---

static SPV_MESH_VS: &[u8] = include_bytes!("spirv/p2l_mesh_vs.spv");
static SPV_MESH_FS: &[u8] = include_bytes!("spirv/p2l_mesh_fs.spv");
static SPV_FULLSCREEN_VS: &[u8] = include_bytes!("spirv/p2l_fullscreen_vs.spv");
static SPV_COMPOSITE_FS: &[u8] = include_bytes!("spirv/p2l_composite_fs.spv");
static SPV_LINE_VS: &[u8] = include_bytes!("spirv/p2l_line_vs.spv");
static SPV_LINE_FS: &[u8] = include_bytes!("spirv/p2l_line_fs.spv");
static SPV_POINT_VS: &[u8] = include_bytes!("spirv/p2l_point_vs.spv");
static SPV_POINT_FS: &[u8] = include_bytes!("spirv/p2l_point_fs.spv");
static SPV_DOWNSAMPLE_FS: &[u8] = include_bytes!("spirv/p2l_downsample_fs.spv");

// --- Dynamic library loader (zero external crates) ---

#[cfg(target_os = "windows")]
const LOAD_LIBRARY_SEARCH_DEFAULT_DIRS: u32 = 0x0000_1000;

#[cfg(target_os = "windows")]
#[link(name = "kernel32", kind = "dylib")]
extern "system" {
    fn LoadLibraryExA(lpLibFileName: *const c_char, hFile: *mut c_void, dwFlags: u32) -> *mut c_void;
    fn GetProcAddress(hModule: *mut c_void, lpProcName: *const c_char) -> *mut c_void;
}

#[cfg(unix)]
#[cfg_attr(
    all(
        any(target_os = "linux", target_os = "android", target_env = "ohos"),
        not(target_env = "musl")
    ),
    link(name = "dl")
)]
extern "C" {
    fn dlopen(filename: *const c_char, flags: i32) -> *mut c_void;
    fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
}

/// Process-pinned Vulkan loader handle.
///
/// Unloading `libvulkan` / `vulkan-1.dll` via `dlclose` / `FreeLibrary` between backend
/// lifetimes triggers ICD teardown/reload races and driver deadlocks (observed on Linux
/// NVIDIA 595.x when backends are created and destroyed across threads). Keeping the
/// loader handle resident for the process lifetime is the Khronos-recommended pattern.
struct DynamicLib {
    handle: *mut c_void,
}

unsafe impl Send for DynamicLib {}
unsafe impl Sync for DynamicLib {}

impl DynamicLib {
    unsafe fn load_vulkan() -> Option<&'static Self> {
        static LOADER: std::sync::OnceLock<Option<DynamicLib>> = std::sync::OnceLock::new();
        LOADER
            .get_or_init(|| Self::open_vulkan_once())
            .as_ref()
    }

    unsafe fn open_vulkan_once() -> Option<Self> {
        #[cfg(target_os = "windows")]
        let candidates: &[&CStr] = &[c"vulkan-1.dll"];

        #[cfg(any(target_os = "macos", target_os = "ios"))]
        let candidates: &[&CStr] = &[
            c"libvulkan.1.dylib",
            c"libvulkan.dylib",
            c"/opt/homebrew/lib/libvulkan.1.dylib",
            c"/usr/local/lib/libvulkan.1.dylib",
            c"libMoltenVK.dylib",
        ];

        #[cfg(all(unix, not(any(target_os = "macos", target_os = "ios"))))]
        let candidates: &[&CStr] = &[c"libvulkan.so.1", c"libvulkan.so"];

        for name in candidates {
            #[cfg(target_os = "windows")]
            let h = LoadLibraryExA(name.as_ptr(), std::ptr::null_mut(), LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);

            #[cfg(any(target_os = "macos", target_os = "ios"))]
            let h = dlopen(name.as_ptr(), 2 | 4); // RTLD_NOW | RTLD_LOCAL

            #[cfg(all(
                unix,
                not(any(target_os = "macos", target_os = "ios")),
                target_os = "android",
                target_pointer_width = "32"
            ))]
            let h = dlopen(name.as_ptr(), 0); // 32-bit Android Bionic RTLD_NOW == 0

            #[cfg(all(
                unix,
                not(any(target_os = "macos", target_os = "ios")),
                not(all(target_os = "android", target_pointer_width = "32"))
            ))]
            let h = dlopen(name.as_ptr(), 2); // RTLD_NOW | RTLD_LOCAL

            if !h.is_null() {
                return Some(Self { handle: h });
            }
        }
        None
    }

    unsafe fn get_symbol(&self, name: &CStr) -> *const c_void {
        #[cfg(target_os = "windows")]
        {
            GetProcAddress(self.handle, name.as_ptr()) as *const c_void
        }
        #[cfg(unix)]
        {
            dlsym(self.handle, name.as_ptr()) as *const c_void
        }
    }
}

// --- Vulkan 1.1 C ABI types & constants ---

type VkBool32 = u32;
type VkFlags = u32;
type VkDeviceSize = u64;
type VkResult = i32;
type VkStructureType = u32;

// Dispatchable handles (pointer-sized on both 32-bit and 64-bit platforms)
type VkInstance = *mut c_void;
type VkPhysicalDevice = *mut c_void;
type VkDevice = *mut c_void;
type VkQueue = *mut c_void;
type VkCommandBuffer = *mut c_void;

// Non-dispatchable handles (always 64-bit across all Vulkan ABIs)
type VkDeviceMemory = u64;
type VkBuffer = u64;
type VkImage = u64;
type VkImageView = u64;
type VkSampler = u64;
type VkShaderModule = u64;
type VkDescriptorSetLayout = u64;
type VkDescriptorPool = u64;
type VkDescriptorSet = u64;
type VkPipelineLayout = u64;
type VkRenderPass = u64;
type VkFramebuffer = u64;
type VkPipeline = u64;
type VkCommandPool = u64;
type VkFence = u64;
type VkPipelineCache = u64;
type VkSemaphore = u64;

const VK_FALSE: VkBool32 = 0;
const VK_TRUE: VkBool32 = 1;
const VK_SUCCESS: VkResult = 0;
const VK_ERROR_OUT_OF_DEVICE_MEMORY: VkResult = -2;
const VK_ERROR_DEVICE_LOST: VkResult = -4;
const VK_ERROR_INCOMPATIBLE_DRIVER: VkResult = -9;
const VK_ERROR_FRAGMENTED_POOL: VkResult = -12;
const VK_ERROR_OUT_OF_POOL_MEMORY: VkResult = -1_000_069_000;
const VK_SUBPASS_EXTERNAL: u32 = !0u32;
const VK_QUEUE_FAMILY_IGNORED: u32 = !0u32;
const VK_LOD_CLAMP_NONE: f32 = 1000.0;
const VK_WHOLE_SIZE: VkDeviceSize = !0u64;

const fn vk_make_version(major: u32, minor: u32, patch: u32) -> u32 {
    (major << 22) | (minor << 12) | patch
}

// VkStructureType
const VK_STRUCTURE_TYPE_APPLICATION_INFO: VkStructureType = 0;
const VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO: VkStructureType = 1;
const VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO: VkStructureType = 2;
const VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO: VkStructureType = 3;
const VK_STRUCTURE_TYPE_SUBMIT_INFO: VkStructureType = 4;
const VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO: VkStructureType = 5;
const VK_STRUCTURE_TYPE_FENCE_CREATE_INFO: VkStructureType = 8;
const VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO: VkStructureType = 12;
const VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO: VkStructureType = 14;
const VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO: VkStructureType = 15;
const VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO: VkStructureType = 16;
const VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO: VkStructureType = 18;
const VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO: VkStructureType = 19;
const VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO: VkStructureType = 20;
const VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO: VkStructureType = 22;
const VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO: VkStructureType = 23;
const VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO: VkStructureType = 24;
const VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO: VkStructureType = 25;
const VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO: VkStructureType = 26;
const VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO: VkStructureType = 27;
const VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO: VkStructureType = 28;
const VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO: VkStructureType = 30;
const VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO: VkStructureType = 31;
const VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO: VkStructureType = 32;
const VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO: VkStructureType = 33;
const VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO: VkStructureType = 34;
const VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET: VkStructureType = 35;
const VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO: VkStructureType = 37;
const VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO: VkStructureType = 38;
const VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO: VkStructureType = 39;
const VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO: VkStructureType = 40;
const VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO: VkStructureType = 42;
const VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO: VkStructureType = 43;
const VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER: VkStructureType = 45;

// VkInstanceCreateFlagBits
const VK_INSTANCE_CREATE_ENUMERATE_PORTABILITY_BIT_KHR: VkFlags = 0x0000_0001;

// VkFormat
const VK_FORMAT_R8G8B8A8_UNORM: u32 = 37;
const VK_FORMAT_B8G8R8A8_UNORM: u32 = 44;
const VK_FORMAT_R32G32_SFLOAT: u32 = 103;
const VK_FORMAT_R32G32B32A32_SFLOAT: u32 = 109;
const VK_FORMAT_S8_UINT: u32 = 127;
const VK_FORMAT_D16_UNORM_S8_UINT: u32 = 128;
const VK_FORMAT_D24_UNORM_S8_UINT: u32 = 129;
const VK_FORMAT_D32_SFLOAT_S8_UINT: u32 = 130;

// VkFormatFeatureFlagBits
const VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT: VkFlags = 0x0000_0001;
const VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT: VkFlags = 0x0000_0080;
const VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT: VkFlags = 0x0000_0100;
const VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT: VkFlags = 0x0000_0200;
const VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT: VkFlags = 0x0000_1000;
const VK_FORMAT_FEATURE_TRANSFER_SRC_BIT: VkFlags = 0x0000_4000;
const VK_FORMAT_FEATURE_TRANSFER_DST_BIT: VkFlags = 0x0000_8000;

// VkPhysicalDeviceType
const VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: u32 = 1;
const VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU: u32 = 2;
const VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU: u32 = 3;
const VK_PHYSICAL_DEVICE_TYPE_CPU: u32 = 4;

// VkQueueFlagBits
const VK_QUEUE_GRAPHICS_BIT: VkFlags = 0x0000_0001;

// VkMemoryPropertyFlagBits
const VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT: VkFlags = 0x0000_0001;
const VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT: VkFlags = 0x0000_0002;
const VK_MEMORY_PROPERTY_HOST_COHERENT_BIT: VkFlags = 0x0000_0004;
const VK_MEMORY_PROPERTY_HOST_CACHED_BIT: VkFlags = 0x0000_0008;

// VkBufferUsageFlagBits
const VK_BUFFER_USAGE_TRANSFER_SRC_BIT: VkFlags = 0x0000_0001;
const VK_BUFFER_USAGE_TRANSFER_DST_BIT: VkFlags = 0x0000_0002;
const VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT: VkFlags = 0x0000_0010;
const VK_BUFFER_USAGE_INDEX_BUFFER_BIT: VkFlags = 0x0000_0040;
const VK_BUFFER_USAGE_VERTEX_BUFFER_BIT: VkFlags = 0x0000_0080;

// VkImageType / VkImageViewType / VkImageTiling / VkSharingMode
const VK_IMAGE_TYPE_2D: u32 = 1;
const VK_IMAGE_VIEW_TYPE_2D: u32 = 1;
const VK_IMAGE_TILING_OPTIMAL: u32 = 0;
const VK_SHARING_MODE_EXCLUSIVE: u32 = 0;

// VkImageUsageFlagBits
const VK_IMAGE_USAGE_TRANSFER_SRC_BIT: VkFlags = 0x0000_0001;
const VK_IMAGE_USAGE_TRANSFER_DST_BIT: VkFlags = 0x0000_0002;
const VK_IMAGE_USAGE_SAMPLED_BIT: VkFlags = 0x0000_0004;
const VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT: VkFlags = 0x0000_0010;
const VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT: VkFlags = 0x0000_0020;

// VkImageLayout
const VK_IMAGE_LAYOUT_UNDEFINED: u32 = 0;
const VK_IMAGE_LAYOUT_GENERAL: u32 = 1;
const VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL: u32 = 2;
const VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL: u32 = 3;
const VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL: u32 = 5;
const VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL: u32 = 6;
const VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL: u32 = 7;
const VK_IMAGE_LAYOUT_PRESENT_SRC_KHR: u32 = 1000001002;

// VkImageAspectFlagBits
const VK_IMAGE_ASPECT_COLOR_BIT: VkFlags = 0x0000_0001;
const VK_IMAGE_ASPECT_DEPTH_BIT: VkFlags = 0x0000_0002;
const VK_IMAGE_ASPECT_STENCIL_BIT: VkFlags = 0x0000_0004;

// VkPipelineStageFlagBits
const VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT: VkFlags = 0x0000_0001;
const VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT: VkFlags = 0x0000_0080;
const VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT: VkFlags = 0x0000_0100;
const VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT: VkFlags = 0x0000_0200;
const VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT: VkFlags = 0x0000_0400;
const VK_PIPELINE_STAGE_TRANSFER_BIT: VkFlags = 0x0000_1000;
const VK_PIPELINE_STAGE_ALL_COMMANDS_BIT: VkFlags = 0x0001_0000;

// VkAccessFlagBits
const VK_ACCESS_SHADER_READ_BIT: VkFlags = 0x0000_0020;
const VK_ACCESS_COLOR_ATTACHMENT_READ_BIT: VkFlags = 0x0000_0080;
const VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT: VkFlags = 0x0000_0100;
const VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT: VkFlags = 0x0000_0200;
const VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT: VkFlags = 0x0000_0400;
const VK_ACCESS_TRANSFER_READ_BIT: VkFlags = 0x0000_0800;
const VK_ACCESS_TRANSFER_WRITE_BIT: VkFlags = 0x0000_1000;

// VkShaderStageFlagBits
const VK_SHADER_STAGE_VERTEX_BIT: VkFlags = 0x0000_0001;
const VK_SHADER_STAGE_FRAGMENT_BIT: VkFlags = 0x0000_0010;

// VkDescriptorType
const VK_DESCRIPTOR_TYPE_SAMPLER: u32 = 0;
const VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE: u32 = 2;
const VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC: u32 = 8;

// VkFilter / VkSamplerMipmapMode / VkSamplerAddressMode
const VK_FILTER_NEAREST: u32 = 0;
const VK_FILTER_LINEAR: u32 = 1;
const VK_SAMPLER_MIPMAP_MODE_NEAREST: u32 = 0;
const VK_SAMPLER_MIPMAP_MODE_LINEAR: u32 = 1;
const VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE: u32 = 2;

// VkAttachmentLoadOp / StoreOp / SubpassContents / PipelineBindPoint
const VK_ATTACHMENT_LOAD_OP_LOAD: u32 = 0;
const VK_ATTACHMENT_STORE_OP_STORE: u32 = 0;
const VK_ATTACHMENT_LOAD_OP_DONT_CARE: u32 = 2;
const VK_ATTACHMENT_STORE_OP_DONT_CARE: u32 = 1;
const VK_SUBPASS_CONTENTS_INLINE: u32 = 0;
const VK_PIPELINE_BIND_POINT_GRAPHICS: u32 = 0;

// VkVertexInputRate / VkPrimitiveTopology / VkPolygonMode / VkCullMode / VkFrontFace
const VK_VERTEX_INPUT_RATE_VERTEX: u32 = 0;
const VK_VERTEX_INPUT_RATE_INSTANCE: u32 = 1;
const VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST: u32 = 3;
const VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP: u32 = 4;
const VK_POLYGON_MODE_FILL: u32 = 0;
const VK_CULL_MODE_NONE: VkFlags = 0;
const VK_CULL_MODE_FRONT_BIT: VkFlags = 1;
const VK_CULL_MODE_BACK_BIT: VkFlags = 2;
const VK_FRONT_FACE_COUNTER_CLOCKWISE: u32 = 0;

// VkBlendFactor / VkBlendOp / VkStencilOp / VkCompareOp / VkDynamicState / VkIndexType
const VK_BLEND_FACTOR_ZERO: u32 = 0;
const VK_BLEND_FACTOR_ONE: u32 = 1;
const VK_BLEND_FACTOR_DST_COLOR: u32 = 4;
const VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA: u32 = 7;
const VK_BLEND_OP_ADD: u32 = 0;

const VK_STENCIL_OP_KEEP: u32 = 0;
const VK_STENCIL_OP_ZERO: u32 = 1;
const VK_STENCIL_OP_REPLACE: u32 = 2;
const VK_STENCIL_OP_INCREMENT_AND_CLAMP: u32 = 3;
const VK_STENCIL_OP_INVERT: u32 = 5;

const VK_COMPARE_OP_EQUAL: u32 = 2;
const VK_COMPARE_OP_NOT_EQUAL: u32 = 5;
const VK_COMPARE_OP_ALWAYS: u32 = 7;

const VK_DYNAMIC_STATE_VIEWPORT: u32 = 0;
const VK_DYNAMIC_STATE_SCISSOR: u32 = 1;
const VK_INDEX_TYPE_UINT32: u32 = 1;

// VkCommandPoolCreateFlagBits / VkCommandBufferLevel / VkCommandBufferUsageFlagBits / VkFenceCreateFlagBits
const VK_COMMAND_POOL_CREATE_TRANSIENT_BIT: VkFlags = 0x0000_0001;
const VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT: VkFlags = 0x0000_0002;
const VK_COMMAND_BUFFER_LEVEL_PRIMARY: u32 = 0;
const VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT: VkFlags = 0x0000_0001;
const VK_FENCE_CREATE_SIGNALED_BIT: VkFlags = 0x0000_0001;

// Feature index in VkPhysicalDeviceFeatures ([VkBool32; 55])
const FEAT_SAMPLER_ANISOTROPY: usize = 19;

// --- Vulkan C ABI structs ---

#[repr(C)]
struct VkApplicationInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    pApplicationName: *const c_char,
    applicationVersion: u32,
    pEngineName: *const c_char,
    engineVersion: u32,
    apiVersion: u32,
}

#[repr(C)]
struct VkInstanceCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    pApplicationInfo: *const VkApplicationInfo,
    enabledLayerCount: u32,
    ppEnabledLayerNames: *const *const c_char,
    enabledExtensionCount: u32,
    ppEnabledExtensionNames: *const *const c_char,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
struct VkExtensionProperties {
    extensionName: [c_char; 256],
    specVersion: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkExtent3D {
    width: u32,
    height: u32,
    depth: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkOffset3D {
    x: i32,
    y: i32,
    z: i32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkOffset2D {
    x: i32,
    y: i32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkExtent2D {
    width: u32,
    height: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkRect2D {
    offset: VkOffset2D,
    extent: VkExtent2D,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkViewport {
    x: f32,
    y: f32,
    width: f32,
    height: f32,
    minDepth: f32,
    maxDepth: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
struct VkQueueFamilyProperties {
    queueFlags: VkFlags,
    queueCount: u32,
    timestampValidBits: u32,
    minImageTransferGranularity: VkExtent3D,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
struct VkPhysicalDeviceLimits {
    maxImageDimension1D: u32,
    maxImageDimension2D: u32,
    maxImageDimension3D: u32,
    maxImageDimensionCube: u32,
    maxImageArrayLayers: u32,
    maxTexelBufferElements: u32,
    maxUniformBufferRange: u32,
    maxStorageBufferRange: u32,
    maxPushConstantsSize: u32,
    maxMemoryAllocationCount: u32,
    maxSamplerAllocationCount: u32,
    bufferImageGranularity: VkDeviceSize,
    sparseAddressSpaceSize: VkDeviceSize,
    maxBoundDescriptorSets: u32,
    maxPerStageDescriptorSamplers: u32,
    maxPerStageDescriptorUniformBuffers: u32,
    maxPerStageDescriptorStorageBuffers: u32,
    maxPerStageDescriptorSampledImages: u32,
    maxPerStageDescriptorStorageImages: u32,
    maxPerStageDescriptorInputAttachments: u32,
    maxPerStageResources: u32,
    maxDescriptorSetSamplers: u32,
    maxDescriptorSetUniformBuffers: u32,
    maxDescriptorSetUniformBuffersDynamic: u32,
    maxDescriptorSetStorageBuffers: u32,
    maxDescriptorSetStorageBuffersDynamic: u32,
    maxDescriptorSetSampledImages: u32,
    maxDescriptorSetStorageImages: u32,
    maxDescriptorSetInputAttachments: u32,
    maxVertexInputAttributes: u32,
    maxVertexInputBindings: u32,
    maxVertexInputAttributeOffset: u32,
    maxVertexInputBindingStride: u32,
    maxVertexOutputComponents: u32,
    maxTessellationGenerationLevel: u32,
    maxTessellationPatchSize: u32,
    maxTessellationControlPerVertexInputComponents: u32,
    maxTessellationControlPerVertexOutputComponents: u32,
    maxTessellationControlPerPatchOutputComponents: u32,
    maxTessellationControlTotalOutputComponents: u32,
    maxTessellationEvaluationInputComponents: u32,
    maxTessellationEvaluationOutputComponents: u32,
    maxGeometryShaderInvocations: u32,
    maxGeometryInputComponents: u32,
    maxGeometryOutputComponents: u32,
    maxGeometryOutputVertices: u32,
    maxGeometryTotalOutputComponents: u32,
    maxFragmentInputComponents: u32,
    maxFragmentOutputAttachments: u32,
    maxFragmentDualSrcAttachments: u32,
    maxFragmentCombinedOutputResources: u32,
    maxComputeSharedMemorySize: u32,
    maxComputeWorkGroupCount: [u32; 3],
    maxComputeWorkGroupInvocations: u32,
    maxComputeWorkGroupSize: [u32; 3],
    subPixelPrecisionBits: u32,
    subTexelPrecisionBits: u32,
    mipmapPrecisionBits: u32,
    maxDrawIndexedIndexValue: u32,
    maxDrawIndirectCount: u32,
    maxSamplerLodBias: f32,
    maxSamplerAnisotropy: f32,
    maxViewports: u32,
    maxViewportDimensions: [u32; 2],
    viewportBoundsRange: [f32; 2],
    viewportSubPixelBits: u32,
    minMemoryMapAlignment: usize,
    minTexelBufferOffsetAlignment: VkDeviceSize,
    minUniformBufferOffsetAlignment: VkDeviceSize,
    minStorageBufferOffsetAlignment: VkDeviceSize,
    minTexelOffset: i32,
    maxTexelOffset: u32,
    minTexelGatherOffset: i32,
    maxTexelGatherOffset: u32,
    minInterpolationOffset: f32,
    maxInterpolationOffset: f32,
    subPixelInterpolationOffsetBits: u32,
    maxFramebufferWidth: u32,
    maxFramebufferHeight: u32,
    maxFramebufferLayers: u32,
    framebufferColorSampleCounts: VkFlags,
    framebufferDepthSampleCounts: VkFlags,
    framebufferStencilSampleCounts: VkFlags,
    framebufferNoAttachmentsSampleCounts: VkFlags,
    maxColorAttachments: u32,
    sampledImageColorSampleCounts: VkFlags,
    sampledImageIntegerSampleCounts: VkFlags,
    sampledImageDepthSampleCounts: VkFlags,
    sampledImageStencilSampleCounts: VkFlags,
    storageImageSampleCounts: VkFlags,
    maxSampleMaskWords: u32,
    timestampComputeAndGraphics: VkBool32,
    timestampPeriod: f32,
    maxClipDistances: u32,
    maxCullDistances: u32,
    maxCombinedClipAndCullDistances: u32,
    discreteQueuePriorities: u32,
    pointSizeRange: [f32; 2],
    lineWidthRange: [f32; 2],
    pointSizeGranularity: f32,
    lineWidthGranularity: f32,
    strictLines: VkBool32,
    standardSampleLocations: VkBool32,
    optimalBufferCopyOffsetAlignment: VkDeviceSize,
    optimalBufferCopyRowPitchAlignment: VkDeviceSize,
    nonCoherentAtomSize: VkDeviceSize,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
struct VkPhysicalDeviceSparseProperties {
    residencyStandard2DBlockShape: VkBool32,
    residencyStandard2DMultisampleBlockShape: VkBool32,
    residencyStandard3DBlockShape: VkBool32,
    residencyAlignedMipSize: VkBool32,
    residencyNonResidentStrict: VkBool32,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
struct VkPhysicalDeviceProperties {
    apiVersion: u32,
    driverVersion: u32,
    vendorID: u32,
    deviceID: u32,
    deviceType: u32,
    deviceName: [c_char; 256],
    pipelineCacheUUID: [u8; 16],
    limits: VkPhysicalDeviceLimits,
    sparseProperties: VkPhysicalDeviceSparseProperties,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkPhysicalDeviceFeatures {
    bits: [VkBool32; 55],
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
struct VkMemoryType {
    propertyFlags: VkFlags,
    heapIndex: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
struct VkMemoryHeap {
    size: VkDeviceSize,
    flags: VkFlags,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
struct VkPhysicalDeviceMemoryProperties {
    memoryTypeCount: u32,
    memoryTypes: [VkMemoryType; 32],
    memoryHeapCount: u32,
    memoryHeaps: [VkMemoryHeap; 16],
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
struct VkFormatProperties {
    linearTilingFeatures: VkFlags,
    optimalTilingFeatures: VkFlags,
    bufferFeatures: VkFlags,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
struct VkImageFormatProperties {
    maxExtent: VkExtent3D,
    maxMipLevels: u32,
    maxArrayLayers: u32,
    sampleCounts: VkFlags,
    maxResourceSize: VkDeviceSize,
}

#[repr(C)]
struct VkDeviceQueueCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    queueFamilyIndex: u32,
    queueCount: u32,
    pQueuePriorities: *const f32,
}

#[repr(C)]
struct VkDeviceCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    queueCreateInfoCount: u32,
    pQueueCreateInfos: *const VkDeviceQueueCreateInfo,
    enabledLayerCount: u32,
    ppEnabledLayerNames: *const *const c_char,
    enabledExtensionCount: u32,
    ppEnabledExtensionNames: *const *const c_char,
    pEnabledFeatures: *const VkPhysicalDeviceFeatures,
}

#[repr(C)]
struct VkMemoryRequirements {
    size: VkDeviceSize,
    alignment: VkDeviceSize,
    memoryTypeBits: u32,
}

#[repr(C)]
struct VkMemoryAllocateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    allocationSize: VkDeviceSize,
    memoryTypeIndex: u32,
}

#[repr(C)]
struct VkBufferCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    size: VkDeviceSize,
    usage: VkFlags,
    sharingMode: u32,
    queueFamilyIndexCount: u32,
    pQueueFamilyIndices: *const u32,
}

#[repr(C)]
struct VkImageCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    imageType: u32,
    format: u32,
    extent: VkExtent3D,
    mipLevels: u32,
    arrayLayers: u32,
    samples: VkFlags,
    tiling: u32,
    usage: VkFlags,
    sharingMode: u32,
    queueFamilyIndexCount: u32,
    pQueueFamilyIndices: *const u32,
    initialLayout: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkComponentMapping {
    r: u32,
    g: u32,
    b: u32,
    a: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkImageSubresourceRange {
    aspectMask: VkFlags,
    baseMipLevel: u32,
    levelCount: u32,
    baseArrayLayer: u32,
    layerCount: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkImageSubresourceLayers {
    aspectMask: VkFlags,
    mipLevel: u32,
    baseArrayLayer: u32,
    layerCount: u32,
}

#[repr(C)]
struct VkImageViewCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    image: VkImage,
    viewType: u32,
    format: u32,
    components: VkComponentMapping,
    subresourceRange: VkImageSubresourceRange,
}

#[repr(C)]
struct VkSamplerCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    magFilter: u32,
    minFilter: u32,
    mipmapMode: u32,
    addressModeU: u32,
    addressModeV: u32,
    addressModeW: u32,
    mipLodBias: f32,
    anisotropyEnable: VkBool32,
    maxAnisotropy: f32,
    compareEnable: VkBool32,
    compareOp: u32,
    minLod: f32,
    maxLod: f32,
    borderColor: u32,
    unnormalizedCoordinates: VkBool32,
}

#[repr(C)]
struct VkShaderModuleCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    codeSize: usize,
    pCode: *const u32,
}

#[repr(C)]
struct VkDescriptorSetLayoutBinding {
    binding: u32,
    descriptorType: u32,
    descriptorCount: u32,
    stageFlags: VkFlags,
    pImmutableSamplers: *const VkSampler,
}

#[repr(C)]
struct VkDescriptorSetLayoutCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    bindingCount: u32,
    pBindings: *const VkDescriptorSetLayoutBinding,
}

#[repr(C)]
struct VkDescriptorPoolSize {
    typ: u32,
    descriptorCount: u32,
}

#[repr(C)]
struct VkDescriptorPoolCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    maxSets: u32,
    poolSizeCount: u32,
    pPoolSizes: *const VkDescriptorPoolSize,
}

#[repr(C)]
struct VkDescriptorSetAllocateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    descriptorPool: VkDescriptorPool,
    descriptorSetCount: u32,
    pSetLayouts: *const VkDescriptorSetLayout,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkDescriptorImageInfo {
    sampler: VkSampler,
    imageView: VkImageView,
    imageLayout: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkDescriptorBufferInfo {
    buffer: VkBuffer,
    offset: VkDeviceSize,
    range: VkDeviceSize,
}

#[repr(C)]
struct VkWriteDescriptorSet {
    sType: VkStructureType,
    pNext: *const c_void,
    dstSet: VkDescriptorSet,
    dstBinding: u32,
    dstArrayElement: u32,
    descriptorCount: u32,
    descriptorType: u32,
    pImageInfo: *const VkDescriptorImageInfo,
    pBufferInfo: *const VkDescriptorBufferInfo,
    pTexelBufferView: *const u64,
}

#[repr(C)]
struct VkPipelineLayoutCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    setLayoutCount: u32,
    pSetLayouts: *const VkDescriptorSetLayout,
    pushConstantRangeCount: u32,
    pPushConstantRanges: *const c_void,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkAttachmentDescription {
    flags: VkFlags,
    format: u32,
    samples: VkFlags,
    loadOp: u32,
    storeOp: u32,
    stencilLoadOp: u32,
    stencilStoreOp: u32,
    initialLayout: u32,
    finalLayout: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkAttachmentReference {
    attachment: u32,
    layout: u32,
}

#[repr(C)]
struct VkSubpassDescription {
    flags: VkFlags,
    pipelineBindPoint: u32,
    inputAttachmentCount: u32,
    pInputAttachments: *const VkAttachmentReference,
    colorAttachmentCount: u32,
    pColorAttachments: *const VkAttachmentReference,
    pResolveAttachments: *const VkAttachmentReference,
    pDepthStencilAttachment: *const VkAttachmentReference,
    preserveAttachmentCount: u32,
    pPreserveAttachments: *const u32,
}

#[repr(C)]
struct VkSubpassDependency {
    srcSubpass: u32,
    dstSubpass: u32,
    srcStageMask: VkFlags,
    dstStageMask: VkFlags,
    srcAccessMask: VkFlags,
    dstAccessMask: VkFlags,
    dependencyFlags: VkFlags,
}

#[repr(C)]
struct VkRenderPassCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    attachmentCount: u32,
    pAttachments: *const VkAttachmentDescription,
    subpassCount: u32,
    pSubpasses: *const VkSubpassDescription,
    dependencyCount: u32,
    pDependencies: *const VkSubpassDependency,
}

#[repr(C)]
struct VkFramebufferCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    renderPass: VkRenderPass,
    attachmentCount: u32,
    pAttachments: *const VkImageView,
    width: u32,
    height: u32,
    layers: u32,
}

#[repr(C)]
struct VkPipelineShaderStageCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    stage: VkFlags,
    module: VkShaderModule,
    pName: *const c_char,
    pSpecializationInfo: *const c_void,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkVertexInputBindingDescription {
    binding: u32,
    stride: u32,
    inputRate: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkVertexInputAttributeDescription {
    location: u32,
    binding: u32,
    format: u32,
    offset: u32,
}

#[repr(C)]
struct VkPipelineVertexInputStateCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    vertexBindingDescriptionCount: u32,
    pVertexBindingDescriptions: *const VkVertexInputBindingDescription,
    vertexAttributeDescriptionCount: u32,
    pVertexAttributeDescriptions: *const VkVertexInputAttributeDescription,
}

#[repr(C)]
struct VkPipelineInputAssemblyStateCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    topology: u32,
    primitiveRestartEnable: VkBool32,
}

#[repr(C)]
struct VkPipelineViewportStateCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    viewportCount: u32,
    pViewports: *const VkViewport,
    scissorCount: u32,
    pScissors: *const VkRect2D,
}

#[repr(C)]
struct VkPipelineRasterizationStateCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    depthClampEnable: VkBool32,
    rasterizerDiscardEnable: VkBool32,
    polygonMode: u32,
    cullMode: VkFlags,
    frontFace: u32,
    depthBiasEnable: VkBool32,
    depthBiasConstantFactor: f32,
    depthBiasClamp: f32,
    depthBiasSlopeFactor: f32,
    lineWidth: f32,
}

#[repr(C)]
struct VkPipelineMultisampleStateCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    rasterizationSamples: VkFlags,
    sampleShadingEnable: VkBool32,
    minSampleShading: f32,
    pSampleMask: *const u32,
    alphaToCoverageEnable: VkBool32,
    alphaToOneEnable: VkBool32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkStencilOpState {
    failOp: u32,
    passOp: u32,
    depthFailOp: u32,
    compareOp: u32,
    compareMask: u32,
    writeMask: u32,
    reference: u32,
}

#[repr(C)]
struct VkPipelineDepthStencilStateCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    depthTestEnable: VkBool32,
    depthWriteEnable: VkBool32,
    depthCompareOp: u32,
    depthBoundsTestEnable: VkBool32,
    stencilTestEnable: VkBool32,
    front: VkStencilOpState,
    back: VkStencilOpState,
    minDepthBounds: f32,
    maxDepthBounds: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkPipelineColorBlendAttachmentState {
    blendEnable: VkBool32,
    srcColorBlendFactor: u32,
    dstColorBlendFactor: u32,
    colorBlendOp: u32,
    srcAlphaBlendFactor: u32,
    dstAlphaBlendFactor: u32,
    alphaBlendOp: u32,
    colorWriteMask: VkFlags,
}

#[repr(C)]
struct VkPipelineColorBlendStateCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    logicOpEnable: VkBool32,
    logicOp: u32,
    attachmentCount: u32,
    pAttachments: *const VkPipelineColorBlendAttachmentState,
    blendConstants: [f32; 4],
}

#[repr(C)]
struct VkPipelineDynamicStateCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    dynamicStateCount: u32,
    pDynamicStates: *const u32,
}

#[repr(C)]
struct VkGraphicsPipelineCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    stageCount: u32,
    pStages: *const VkPipelineShaderStageCreateInfo,
    pVertexInputState: *const VkPipelineVertexInputStateCreateInfo,
    pInputAssemblyState: *const VkPipelineInputAssemblyStateCreateInfo,
    pTessellationState: *const c_void,
    pViewportState: *const VkPipelineViewportStateCreateInfo,
    pRasterizationState: *const VkPipelineRasterizationStateCreateInfo,
    pMultisampleState: *const VkPipelineMultisampleStateCreateInfo,
    pDepthStencilState: *const VkPipelineDepthStencilStateCreateInfo,
    pColorBlendState: *const VkPipelineColorBlendStateCreateInfo,
    pDynamicState: *const VkPipelineDynamicStateCreateInfo,
    layout: VkPipelineLayout,
    renderPass: VkRenderPass,
    subpass: u32,
    basePipelineHandle: VkPipeline,
    basePipelineIndex: i32,
}

#[repr(C)]
struct VkCommandPoolCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    queueFamilyIndex: u32,
}

#[repr(C)]
struct VkCommandBufferAllocateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    commandPool: VkCommandPool,
    level: u32,
    commandBufferCount: u32,
}

#[repr(C)]
struct VkCommandBufferBeginInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
    pInheritanceInfo: *const c_void,
}

#[repr(C)]
struct VkFenceCreateInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    flags: VkFlags,
}

#[repr(C)]
struct VkSubmitInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    waitSemaphoreCount: u32,
    pWaitSemaphores: *const VkSemaphore,
    pWaitDstStageMask: *const VkFlags,
    commandBufferCount: u32,
    pCommandBuffers: *const VkCommandBuffer,
    signalSemaphoreCount: u32,
    pSignalSemaphores: *const VkSemaphore,
}

#[repr(C)]
#[derive(Clone, Copy)]
union VkClearColorValue {
    float32: [f32; 4],
    int32: [i32; 4],
    uint32: [u32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkClearDepthStencilValue {
    depth: f32,
    stencil: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
union VkClearValue {
    color: VkClearColorValue,
    depthStencil: VkClearDepthStencilValue,
}

#[repr(C)]
struct VkRenderPassBeginInfo {
    sType: VkStructureType,
    pNext: *const c_void,
    renderPass: VkRenderPass,
    framebuffer: VkFramebuffer,
    renderArea: VkRect2D,
    clearValueCount: u32,
    pClearValues: *const VkClearValue,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkClearAttachment {
    aspectMask: VkFlags,
    colorAttachment: u32,
    clearValue: VkClearValue,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct VkClearRect {
    rect: VkRect2D,
    baseArrayLayer: u32,
    layerCount: u32,
}

#[repr(C)]
struct VkImageMemoryBarrier {
    sType: VkStructureType,
    pNext: *const c_void,
    srcAccessMask: VkFlags,
    dstAccessMask: VkFlags,
    oldLayout: u32,
    newLayout: u32,
    srcQueueFamilyIndex: u32,
    dstQueueFamilyIndex: u32,
    image: VkImage,
    subresourceRange: VkImageSubresourceRange,
}

#[repr(C)]
struct VkBufferImageCopy {
    bufferOffset: VkDeviceSize,
    bufferRowLength: u32,
    bufferImageHeight: u32,
    imageSubresource: VkImageSubresourceLayers,
    imageOffset: VkOffset3D,
    imageExtent: VkExtent3D,
}

#[repr(C)]
struct VkImageCopy {
    srcSubresource: VkImageSubresourceLayers,
    srcOffset: VkOffset3D,
    dstSubresource: VkImageSubresourceLayers,
    dstOffset: VkOffset3D,
    extent: VkExtent3D,
}

#[repr(C)]
struct VkImageResolve {
    srcSubresource: VkImageSubresourceLayers,
    srcOffset: VkOffset3D,
    dstSubresource: VkImageSubresourceLayers,
    dstOffset: VkOffset3D,
    extent: VkExtent3D,
}

// Compile-time sanity check on VkPhysicalDeviceLimits layout (504 bytes on 64-bit).
#[cfg(target_pointer_width = "64")]
const _: () = assert!(std::mem::size_of::<VkPhysicalDeviceLimits>() == 504);

// --- Vulkan function pointer tables ---

type PFN_vkGetInstanceProcAddr =
    unsafe extern "system" fn(VkInstance, *const c_char) -> *const c_void;
type PFN_vkGetDeviceProcAddr = unsafe extern "system" fn(VkDevice, *const c_char) -> *const c_void;

#[allow(dead_code)]
struct VkInstanceFns {
    get_instance_proc_addr: PFN_vkGetInstanceProcAddr,
    destroy_instance: Option<unsafe extern "system" fn(VkInstance, *const c_void)>,
    get_physical_device_properties:
        unsafe extern "system" fn(VkPhysicalDevice, *mut VkPhysicalDeviceProperties),
    get_physical_device_memory_properties:
        unsafe extern "system" fn(VkPhysicalDevice, *mut VkPhysicalDeviceMemoryProperties),
    get_physical_device_format_properties:
        unsafe extern "system" fn(VkPhysicalDevice, u32, *mut VkFormatProperties),
    get_physical_device_image_format_properties: Option<
        unsafe extern "system" fn(
            VkPhysicalDevice,
            u32,
            u32,
            u32,
            VkFlags,
            VkFlags,
            *mut VkImageFormatProperties,
        ) -> VkResult,
    >,
}

struct VkDeviceFns {
    destroy_device: unsafe extern "system" fn(VkDevice, *const c_void),
    queue_submit: unsafe extern "system" fn(VkQueue, u32, *const VkSubmitInfo, VkFence) -> VkResult,
    queue_wait_idle: unsafe extern "system" fn(VkQueue) -> VkResult,

    allocate_memory: unsafe extern "system" fn(
        VkDevice,
        *const VkMemoryAllocateInfo,
        *const c_void,
        *mut VkDeviceMemory,
    ) -> VkResult,
    free_memory: unsafe extern "system" fn(VkDevice, VkDeviceMemory, *const c_void),
    map_memory: unsafe extern "system" fn(
        VkDevice,
        VkDeviceMemory,
        VkDeviceSize,
        VkDeviceSize,
        VkFlags,
        *mut *mut c_void,
    ) -> VkResult,
    unmap_memory: unsafe extern "system" fn(VkDevice, VkDeviceMemory),

    create_buffer: unsafe extern "system" fn(
        VkDevice,
        *const VkBufferCreateInfo,
        *const c_void,
        *mut VkBuffer,
    ) -> VkResult,
    destroy_buffer: unsafe extern "system" fn(VkDevice, VkBuffer, *const c_void),
    get_buffer_memory_requirements:
        unsafe extern "system" fn(VkDevice, VkBuffer, *mut VkMemoryRequirements),
    bind_buffer_memory:
        unsafe extern "system" fn(VkDevice, VkBuffer, VkDeviceMemory, VkDeviceSize) -> VkResult,

    create_image: unsafe extern "system" fn(
        VkDevice,
        *const VkImageCreateInfo,
        *const c_void,
        *mut VkImage,
    ) -> VkResult,
    destroy_image: unsafe extern "system" fn(VkDevice, VkImage, *const c_void),
    get_image_memory_requirements:
        unsafe extern "system" fn(VkDevice, VkImage, *mut VkMemoryRequirements),
    bind_image_memory:
        unsafe extern "system" fn(VkDevice, VkImage, VkDeviceMemory, VkDeviceSize) -> VkResult,

    create_image_view: unsafe extern "system" fn(
        VkDevice,
        *const VkImageViewCreateInfo,
        *const c_void,
        *mut VkImageView,
    ) -> VkResult,
    destroy_image_view: unsafe extern "system" fn(VkDevice, VkImageView, *const c_void),

    create_sampler: unsafe extern "system" fn(
        VkDevice,
        *const VkSamplerCreateInfo,
        *const c_void,
        *mut VkSampler,
    ) -> VkResult,
    destroy_sampler: unsafe extern "system" fn(VkDevice, VkSampler, *const c_void),

    create_shader_module: unsafe extern "system" fn(
        VkDevice,
        *const VkShaderModuleCreateInfo,
        *const c_void,
        *mut VkShaderModule,
    ) -> VkResult,
    destroy_shader_module: unsafe extern "system" fn(VkDevice, VkShaderModule, *const c_void),

    create_descriptor_set_layout: unsafe extern "system" fn(
        VkDevice,
        *const VkDescriptorSetLayoutCreateInfo,
        *const c_void,
        *mut VkDescriptorSetLayout,
    ) -> VkResult,
    destroy_descriptor_set_layout:
        unsafe extern "system" fn(VkDevice, VkDescriptorSetLayout, *const c_void),

    create_descriptor_pool: unsafe extern "system" fn(
        VkDevice,
        *const VkDescriptorPoolCreateInfo,
        *const c_void,
        *mut VkDescriptorPool,
    ) -> VkResult,
    destroy_descriptor_pool: unsafe extern "system" fn(VkDevice, VkDescriptorPool, *const c_void),
    reset_descriptor_pool: unsafe extern "system" fn(VkDevice, VkDescriptorPool, VkFlags) -> VkResult,
    allocate_descriptor_sets: unsafe extern "system" fn(
        VkDevice,
        *const VkDescriptorSetAllocateInfo,
        *mut VkDescriptorSet,
    ) -> VkResult,
    update_descriptor_sets: unsafe extern "system" fn(
        VkDevice,
        u32,
        *const VkWriteDescriptorSet,
        u32,
        *const c_void,
    ),

    create_pipeline_layout: unsafe extern "system" fn(
        VkDevice,
        *const VkPipelineLayoutCreateInfo,
        *const c_void,
        *mut VkPipelineLayout,
    ) -> VkResult,
    destroy_pipeline_layout: unsafe extern "system" fn(VkDevice, VkPipelineLayout, *const c_void),

    create_render_pass: unsafe extern "system" fn(
        VkDevice,
        *const VkRenderPassCreateInfo,
        *const c_void,
        *mut VkRenderPass,
    ) -> VkResult,
    destroy_render_pass: unsafe extern "system" fn(VkDevice, VkRenderPass, *const c_void),

    create_framebuffer: unsafe extern "system" fn(
        VkDevice,
        *const VkFramebufferCreateInfo,
        *const c_void,
        *mut VkFramebuffer,
    ) -> VkResult,
    destroy_framebuffer: unsafe extern "system" fn(VkDevice, VkFramebuffer, *const c_void),

    create_graphics_pipelines: unsafe extern "system" fn(
        VkDevice,
        VkPipelineCache,
        u32,
        *const VkGraphicsPipelineCreateInfo,
        *const c_void,
        *mut VkPipeline,
    ) -> VkResult,
    destroy_pipeline: unsafe extern "system" fn(VkDevice, VkPipeline, *const c_void),

    create_command_pool: unsafe extern "system" fn(
        VkDevice,
        *const VkCommandPoolCreateInfo,
        *const c_void,
        *mut VkCommandPool,
    ) -> VkResult,
    destroy_command_pool: unsafe extern "system" fn(VkDevice, VkCommandPool, *const c_void),
    reset_command_pool: unsafe extern "system" fn(VkDevice, VkCommandPool, VkFlags) -> VkResult,
    allocate_command_buffers: unsafe extern "system" fn(
        VkDevice,
        *const VkCommandBufferAllocateInfo,
        *mut VkCommandBuffer,
    ) -> VkResult,
    free_command_buffers:
        unsafe extern "system" fn(VkDevice, VkCommandPool, u32, *const VkCommandBuffer),
    begin_command_buffer:
        unsafe extern "system" fn(VkCommandBuffer, *const VkCommandBufferBeginInfo) -> VkResult,
    end_command_buffer: unsafe extern "system" fn(VkCommandBuffer) -> VkResult,

    create_fence: unsafe extern "system" fn(
        VkDevice,
        *const VkFenceCreateInfo,
        *const c_void,
        *mut VkFence,
    ) -> VkResult,
    destroy_fence: unsafe extern "system" fn(VkDevice, VkFence, *const c_void),
    reset_fences: unsafe extern "system" fn(VkDevice, u32, *const VkFence) -> VkResult,
    get_fence_status: unsafe extern "system" fn(VkDevice, VkFence) -> VkResult,
    wait_for_fences:
        unsafe extern "system" fn(VkDevice, u32, *const VkFence, VkBool32, u64) -> VkResult,

    cmd_pipeline_barrier: unsafe extern "system" fn(
        VkCommandBuffer,
        VkFlags,
        VkFlags,
        VkFlags,
        u32,
        *const c_void,
        u32,
        *const c_void,
        u32,
        *const VkImageMemoryBarrier,
    ),
    cmd_begin_render_pass:
        unsafe extern "system" fn(VkCommandBuffer, *const VkRenderPassBeginInfo, u32),
    cmd_end_render_pass: unsafe extern "system" fn(VkCommandBuffer),
    cmd_clear_attachments: unsafe extern "system" fn(
        VkCommandBuffer,
        u32,
        *const VkClearAttachment,
        u32,
        *const VkClearRect,
    ),
    cmd_clear_color_image: unsafe extern "system" fn(
        VkCommandBuffer,
        VkImage,
        u32,
        *const VkClearColorValue,
        u32,
        *const VkImageSubresourceRange,
    ),
    cmd_bind_pipeline: unsafe extern "system" fn(VkCommandBuffer, u32, VkPipeline),
    cmd_set_viewport: unsafe extern "system" fn(VkCommandBuffer, u32, u32, *const VkViewport),
    cmd_set_scissor: unsafe extern "system" fn(VkCommandBuffer, u32, u32, *const VkRect2D),
    cmd_bind_descriptor_sets: unsafe extern "system" fn(
        VkCommandBuffer,
        u32,
        VkPipelineLayout,
        u32,
        u32,
        *const VkDescriptorSet,
        u32,
        *const u32,
    ),
    cmd_bind_vertex_buffers: unsafe extern "system" fn(
        VkCommandBuffer,
        u32,
        u32,
        *const VkBuffer,
        *const VkDeviceSize,
    ),
    cmd_bind_index_buffer:
        unsafe extern "system" fn(VkCommandBuffer, VkBuffer, VkDeviceSize, u32),
    cmd_draw: unsafe extern "system" fn(VkCommandBuffer, u32, u32, u32, u32),
    cmd_draw_indexed: unsafe extern "system" fn(VkCommandBuffer, u32, u32, u32, i32, u32),
    cmd_copy_buffer_to_image: unsafe extern "system" fn(
        VkCommandBuffer,
        VkBuffer,
        VkImage,
        u32,
        u32,
        *const VkBufferImageCopy,
    ),
    cmd_copy_image_to_buffer: unsafe extern "system" fn(
        VkCommandBuffer,
        VkImage,
        u32,
        VkBuffer,
        u32,
        *const VkBufferImageCopy,
    ),
    cmd_copy_image: unsafe extern "system" fn(
        VkCommandBuffer,
        VkImage,
        u32,
        VkImage,
        u32,
        u32,
        *const VkImageCopy,
    ),
    cmd_resolve_image: unsafe extern "system" fn(
        VkCommandBuffer,
        VkImage,
        u32,
        VkImage,
        u32,
        u32,
        *const VkImageResolve,
    ),
}

unsafe fn load_inst_sym<T>(
    gipa: PFN_vkGetInstanceProcAddr,
    inst: VkInstance,
    lib: Option<&DynamicLib>,
    name: &CStr,
) -> Result<T, String> {
    let mut p = gipa(inst, name.as_ptr());
    if p.is_null() && !inst.is_null() {
        p = gipa(ptr::null_mut(), name.as_ptr());
    }
    if p.is_null() {
        if let Some(l) = lib {
            p = l.get_symbol(name);
        }
    }
    if p.is_null() {
        return Err(format!(
            "Failed to load Vulkan instance symbol `{}`",
            name.to_string_lossy()
        ));
    }
    Ok(std::mem::transmute_copy(&p))
}

unsafe fn load_dev_sym<T>(
    gdpa: PFN_vkGetDeviceProcAddr,
    gipa: PFN_vkGetInstanceProcAddr,
    inst: VkInstance,
    dev: VkDevice,
    name: &CStr,
) -> Result<T, String> {
    let mut p = gdpa(dev, name.as_ptr());
    if p.is_null() {
        p = gipa(inst, name.as_ptr());
    }
    if p.is_null() {
        return Err(format!(
            "Failed to load Vulkan device symbol `{}`",
            name.to_string_lossy()
        ));
    }
    Ok(std::mem::transmute_copy(&p))
}

// --- Shared 144-byte uniform buffer layout (matches `p2l_vulkan.wgsl`) ---

#[repr(C)]
#[derive(Clone, Copy)]
struct ShaderUniforms {
    v0: [f32; 4],
    v1: [f32; 4],
    v2: [f32; 4],
    v3: [f32; 4],
    v4: [f32; 4],
    i5: [i32; 4],
    v6: [f32; 4],
    v7: [f32; 4],
    v8: [f32; 4],
}

const _: () = assert!(std::mem::size_of::<ShaderUniforms>() == 144);

// --- Internal GPU resource structs ---

const MAX_FRAMES_IN_FLIGHT: usize = 3;
const DESC_POOL_MAX_SETS: u32 = 512;

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct RenderPassKey {
    samples: u8,
    has_stencil: bool,
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct PsoKey {
    /// 0 = mesh, 1 = composite, 2 = line, 3 = point, 4 = downsample
    program: u8,
    samples: u8,
    has_stencil: bool,
    /// 0 = replace, 1 = source over, 2 = cubism add, 3 = cubism multiply
    blend: u8,
    /// 0 = none, 1 = back (ccw front), 2 = front (cw front)
    cull: u8,
    /// 0 = disabled, 1 = write 1, 2 = eq 1, 3 = invert even-odd, 4 = cover != 0 & zero, 5 = once eq 0 incr
    stencil: u8,
    color_write: bool,
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct DescKey {
    ubo_buf: VkBuffer,
    tex0: VkImageView,
    tex1: VkImageView,
    tex2: VkImageView,
    samp0: VkSampler,
}

const HOST_SLAB_SIZE: u64 = 8 * 1024 * 1024;
const HOST_SLAB_MAX_ALLOC: u64 = 4 * 1024 * 1024;

#[derive(Clone, Copy, Default)]
struct HostMemHandle {
    /// `Some((slab_id, offset, size))` if sub-allocated from `HostSlabPool`,
    /// `None` if backed by a dedicated `VkDeviceMemory` allocation in `memory`.
    slab: Option<(usize, u64, u64)>,
    memory: VkDeviceMemory,
}

impl HostMemHandle {
    #[inline]
    fn is_valid(&self) -> bool {
        self.slab.is_some() || self.memory != 0
    }
}

struct HostSlab {
    mem_type_idx: u32,
    memory: VkDeviceMemory,
    size: u64,
    mapped: *mut u8,
    /// Disjoint free byte ranges `(offset, len)` kept sorted by `offset` and coalesced.
    free_spans: Vec<(u64, u64)>,
}

#[derive(Default)]
struct HostSlabPool {
    slabs: Vec<Option<HostSlab>>,
}

#[inline]
fn align_up_u64(value: u64, align: u64) -> Option<u64> {
    let a = align.max(1);
    let rem = value % a;
    if rem == 0 {
        Some(value)
    } else {
        value.checked_add(a - rem)
    }
}

impl HostSlabPool {
    unsafe fn alloc(
        &mut self,
        dev: VkDevice,
        dev_fns: &VkDeviceFns,
        mem_type_idx: u32,
        size: u64,
        align: u64,
    ) -> Result<(HostMemHandle, VkDeviceMemory, u64, *mut u8), VkResult> {
        let alloc_size = size.max(1);
        let alloc_align = align.max(64);

        // Try existing slabs of the matching memory type first.
        for (slab_id, slot) in self.slabs.iter_mut().enumerate() {
            let Some(slab) = slot.as_mut() else {
                continue;
            };
            if slab.mem_type_idx != mem_type_idx {
                continue;
            }
            if let Some((offset, actual_size)) = Self::try_alloc_in_slab(slab, alloc_size, alloc_align) {
                let handle = HostMemHandle {
                    slab: Some((slab_id, offset, actual_size)),
                    memory: 0,
                };
                return Ok((handle, slab.memory, offset, slab.mapped.add(offset as usize)));
            }
        }

        // Allocate a new persistently mapped host-visible slab.
        let slab_size = HOST_SLAB_SIZE.max(alloc_size);
        let mai = VkMemoryAllocateInfo {
            sType: VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            pNext: ptr::null(),
            allocationSize: slab_size,
            memoryTypeIndex: mem_type_idx,
        };
        let mut memory: VkDeviceMemory = 0;
        let r = (dev_fns.allocate_memory)(dev, &mai, ptr::null(), &mut memory);
        if r != VK_SUCCESS || memory == 0 {
            return Err(r);
        }
        let mut mapped: *mut c_void = ptr::null_mut();
        let mr = (dev_fns.map_memory)(dev, memory, 0, VK_WHOLE_SIZE, 0, &mut mapped);
        if mr != VK_SUCCESS || mapped.is_null() {
            (dev_fns.free_memory)(dev, memory, ptr::null());
            return Err(if mr != VK_SUCCESS { mr } else { -1 });
        }
        let mut slab = HostSlab {
            mem_type_idx,
            memory,
            size: slab_size,
            mapped: mapped as *mut u8,
            free_spans: vec![(0, slab_size)],
        };
        let Some((offset, actual_size)) = Self::try_alloc_in_slab(&mut slab, alloc_size, alloc_align) else {
            (dev_fns.unmap_memory)(dev, memory);
            (dev_fns.free_memory)(dev, memory, ptr::null());
            return Err(-1);
        };
        let ptr_out = slab.mapped.add(offset as usize);
        let slab_id = if let Some(empty_idx) = self.slabs.iter().position(|s| s.is_none()) {
            self.slabs[empty_idx] = Some(slab);
            empty_idx
        } else {
            let idx = self.slabs.len();
            self.slabs.push(Some(slab));
            idx
        };
        let handle = HostMemHandle {
            slab: Some((slab_id, offset, actual_size)),
            memory: 0,
        };
        Ok((handle, memory, offset, ptr_out))
    }

    fn try_alloc_in_slab(slab: &mut HostSlab, size: u64, align: u64) -> Option<(u64, u64)> {
        for idx in 0..slab.free_spans.len() {
            let (span_off, span_len) = slab.free_spans[idx];
            let Some(aligned) = align_up_u64(span_off, align) else {
                continue;
            };
            let Some(end) = aligned.checked_add(size) else {
                continue;
            };
            let Some(span_end) = span_off.checked_add(span_len) else {
                continue;
            };
            if end <= span_end {
                let left_len = aligned - span_off;
                let right_len = span_end - end;
                if left_len > 0 && right_len > 0 {
                    slab.free_spans[idx] = (span_off, left_len);
                    slab.free_spans.insert(idx + 1, (end, right_len));
                } else if left_len > 0 {
                    slab.free_spans[idx] = (span_off, left_len);
                } else if right_len > 0 {
                    slab.free_spans[idx] = (end, right_len);
                } else {
                    slab.free_spans.remove(idx);
                }
                return Some((aligned, size));
            }
        }
        None
    }

    unsafe fn free(
        &mut self,
        dev: VkDevice,
        dev_fns: &VkDeviceFns,
        slab_id: usize,
        offset: u64,
        size: u64,
    ) {
        if size == 0 {
            return;
        }
        let Some(Some(slab)) = self.slabs.get_mut(slab_id) else {
            return;
        };
        let pos = slab
            .free_spans
            .binary_search_by_key(&offset, |&(o, _)| o)
            .unwrap_or_else(|p| p);
        slab.free_spans.insert(pos, (offset, size));
        // Coalesce with next span
        if pos + 1 < slab.free_spans.len() {
            let (cur_o, cur_l) = slab.free_spans[pos];
            let (nxt_o, nxt_l) = slab.free_spans[pos + 1];
            if cur_o + cur_l == nxt_o {
                slab.free_spans[pos] = (cur_o, cur_l + nxt_l);
                slab.free_spans.remove(pos + 1);
            }
        }
        // Coalesce with previous span
        if pos > 0 {
            let (prv_o, prv_l) = slab.free_spans[pos - 1];
            let (cur_o, cur_l) = slab.free_spans[pos];
            if prv_o + prv_l == cur_o {
                slab.free_spans[pos - 1] = (prv_o, prv_l + cur_l);
                slab.free_spans.remove(pos);
            }
        }

        // Release completely empty extra slabs (keep one slab of the same memory type warm).
        let is_completely_free = slab.free_spans.len() == 1
            && slab.free_spans[0].0 == 0
            && slab.free_spans[0].1 == slab.size;
        let mem_type_idx = slab.mem_type_idx;
        if is_completely_free {
            let peer_count = self
                .slabs
                .iter()
                .enumerate()
                .filter(|&(i, s)| i != slab_id && s.as_ref().is_some_and(|sl| sl.mem_type_idx == mem_type_idx))
                .count();
            if peer_count > 0 {
                if let Some(old) = self.slabs[slab_id].take() {
                    if old.memory != 0 {
                        (dev_fns.unmap_memory)(dev, old.memory);
                        (dev_fns.free_memory)(dev, old.memory, ptr::null());
                    }
                }
            }
        }
    }

    unsafe fn destroy_all(&mut self, dev: VkDevice, dev_fns: &VkDeviceFns) {
        for slab in self.slabs.drain(..).flatten() {
            if slab.memory != 0 {
                (dev_fns.unmap_memory)(dev, slab.memory);
                (dev_fns.free_memory)(dev, slab.memory, ptr::null());
            }
        }
    }

    #[cfg(test)]
    fn active_slab_count(&self) -> usize {
        self.slabs.iter().filter(|s| s.is_some()).count()
    }
}

struct VkBufferAlloc {
    buffer: VkBuffer,
    mem: HostMemHandle,
    capacity: usize,
    mapped: *mut u8,
}

impl Default for VkBufferAlloc {
    fn default() -> Self {
        Self {
            buffer: 0,
            mem: HostMemHandle::default(),
            capacity: 0,
            mapped: ptr::null_mut(),
        }
    }
}

struct VkImageAlloc {
    image: VkImage,
    memory: VkDeviceMemory,
    view: VkImageView,
    width: u32,
    height: u32,
    mip_levels: u32,
    samples: u32,
    layout: u32,
}

impl Default for VkImageAlloc {
    fn default() -> Self {
        Self {
            image: 0,
            memory: 0,
            view: 0,
            width: 0,
            height: 0,
            mip_levels: 1,
            samples: 1,
            layout: VK_IMAGE_LAYOUT_UNDEFINED,
        }
    }
}

struct VkTextureEntry {
    img: VkImageAlloc,
    filtering: i32,
}

#[derive(Default)]
struct VkMeshEntry {
    pos: VkBufferAlloc,
    uv: VkBufferAlloc,
    idx: VkBufferAlloc,
    idx_count: u32,
    last_draw_seq: u64,
}

struct VkOffscreen {
    color: VkImageAlloc,
    stencil: Option<VkImageAlloc>,
    fb: VkFramebuffer,
    width: u32,
    height: u32,
}

enum RetiredResource {
    Buffer(VkBuffer, HostMemHandle),
    Image(VkImage, VkDeviceMemory, VkImageView),
    Framebuffer(VkFramebuffer),
}

struct PendingUpload {
    fence: VkFence,
    cmd_buf: VkCommandBuffer,
    staging_buf: VkBuffer,
    staging_mem: HostMemHandle,
    seq: u64,
}

struct FrameSlot {
    cmd_pool: VkCommandPool,
    cmd_buf: VkCommandBuffer,
    fence: VkFence,
    submitted: bool,
    submit_seq: u64,
    desc_pools: Vec<VkDescriptorPool>,
    active_desc_pool: usize,
    desc_cache: HashMap<DescKey, VkDescriptorSet>,
    ubo_buf: VkBufferAlloc,
    ubo_cursor: usize,
    vtx_buf: VkBufferAlloc,
    vtx_cursor: usize,
    old_buffers: Vec<(VkBuffer, HostMemHandle)>,
}

pub struct VulkanTarget {
    capacity_width: u32,
    capacity_height: u32,
    effective_samples: u32,
    effective_scale: u32,
    resolve_img: VkImageAlloc,
    resolve_fb: VkFramebuffer,
    resolve_no_ds_fb: VkFramebuffer,
    msaa_img: Option<VkImageAlloc>,
    msaa_fb: VkFramebuffer,
    ssaa_img: Option<VkImageAlloc>,
    ssaa_fb: VkFramebuffer,
    ds_img: Option<VkImageAlloc>,
    external_layout: u32,
}

pub struct VulkanBackend {
    _lib: Option<&'static DynamicLib>,
    inst_fns: VkInstanceFns,
    dev_fns: VkDeviceFns,
    instance: VkInstance,
    physical_device: VkPhysicalDevice,
    device: VkDevice,
    queue: VkQueue,
    queue_family: u32,
    owns_instance: bool,
    owns_device: bool,

    adapter_name: CString,
    mem_props: VkPhysicalDeviceMemoryProperties,
    limits: VkPhysicalDeviceLimits,
    anisotropy_enabled: bool,
    color_format: u32,
    stencil_format: u32,
    stencil_aspect: VkFlags,
    ubo_align: usize,

    // Shared immutable pipeline state
    desc_set_layout: VkDescriptorSetLayout,
    pipeline_layout: VkPipelineLayout,
    samplers: [VkSampler; 6],
    dummy_tex: VkImageAlloc,

    // Shader modules
    sm_mesh_vs: VkShaderModule,
    sm_mesh_fs: VkShaderModule,
    sm_full_vs: VkShaderModule,
    sm_comp_fs: VkShaderModule,
    sm_line_vs: VkShaderModule,
    sm_line_fs: VkShaderModule,
    sm_point_vs: VkShaderModule,
    sm_point_fs: VkShaderModule,
    sm_down_fs: VkShaderModule,

    render_passes: HashMap<RenderPassKey, VkRenderPass>,
    pipelines: HashMap<PsoKey, VkPipeline>,

    // Per-frame execution rings + async upload pool + host slab pool
    frames: Vec<FrameSlot>,
    frame_cursor: usize,
    upload_pool: VkCommandPool,
    pending_uploads: VecDeque<PendingUpload>,
    next_seq: u64,
    completed_seq: u64,
    retired: VecDeque<(u64, RetiredResource)>,
    host_slabs: HostSlabPool,
    readback_buf: VkBufferAlloc,
    device_lost: bool,

    // Offscreen shared surfaces
    layers: Vec<VkOffscreen>,
    mask_offscreen: Option<VkOffscreen>,
    snapshot_img: Option<VkImageAlloc>,

    // User resources
    next_tex_id: u32,
    textures: HashMap<u32, VkTextureEntry>,
    meshes: HashMap<u32, VkMeshEntry>,
}

// --- Helper functions ---

#[inline]
fn align_up(value: usize, align: usize) -> usize {
    let a = align.max(1);
    (value + a - 1) & !(a - 1)
}

fn cstr_from_buf(buf: &[c_char]) -> CString {
    let bytes: Vec<u8> = buf
        .iter()
        .take_while(|&&c| c != 0)
        .map(|&c| c as u8)
        .collect();
    if bytes.is_empty() {
        CString::new("Vulkan GPU").unwrap()
    } else {
        CString::new(bytes).unwrap_or_else(|_| CString::new("Vulkan GPU").unwrap())
    }
}

fn layout_stage_and_access(layout: u32) -> (VkFlags, VkFlags) {
    match layout {
        VK_IMAGE_LAYOUT_UNDEFINED => (VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0),
        VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL => (
            VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
            VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
        ),
        VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL => (
            VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
            VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
        ),
        VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL => (
            VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
            VK_ACCESS_SHADER_READ_BIT,
        ),
        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL => (
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_ACCESS_TRANSFER_READ_BIT,
        ),
        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL => (
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_ACCESS_TRANSFER_WRITE_BIT,
        ),
        VK_IMAGE_LAYOUT_PRESENT_SRC_KHR => (VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0),
        // Covers VK_IMAGE_LAYOUT_GENERAL and any future external layout
        _ => (
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                | VK_ACCESS_SHADER_READ_BIT
                | VK_ACCESS_TRANSFER_READ_BIT
                | VK_ACCESS_TRANSFER_WRITE_BIT,
        ),
    }
}

fn bgra_to_rgba_in_place(pixels: &mut [u8]) {
    for px in pixels.chunks_exact_mut(4) {
        px.swap(0, 2);
    }
}

fn rgba_from_bgra_copy(src_bgra: &[u8], dst_rgba: &mut [u8]) {
    for (s, d) in src_bgra.chunks_exact(4).zip(dst_rgba.chunks_exact_mut(4)) {
        d[0] = s[2];
        d[1] = s[1];
        d[2] = s[0];
        d[3] = s[3];
    }
}

impl VulkanBackend {
    pub fn new(init: Option<&VulkanInit>) -> Result<Self, String> {
        unsafe { Self::new_inner(init) }
    }

    unsafe fn new_inner(init: Option<&VulkanInit>) -> Result<Self, String> {
        if let Some(i) = init {
            if i.struct_size != 0 && (i.struct_size as usize) < std::mem::size_of::<VulkanInit>() {
                return Err(format!(
                    "VulkanInit.struct_size ({}) is smaller than expected ({})",
                    i.struct_size,
                    std::mem::size_of::<VulkanInit>()
                ));
            }
            let any_handle = i.instance != 0
                || i.physical_device != 0
                || i.device != 0
                || i.graphics_queue != 0;
            let all_handles = i.instance != 0
                && i.physical_device != 0
                && i.device != 0
                && i.graphics_queue != 0;
            if any_handle && !all_handles {
                return Err(
                    "VulkanInit has partial borrow handles; instance, physical_device, device, and graphics_queue must all be non-zero or all be zero"
                        .to_string(),
                );
            }
        }

        let borrow_mode = init.is_some_and(|i| {
            i.instance != 0 && i.device != 0 && i.physical_device != 0 && i.graphics_queue != 0
        });

        struct OwnedVkGuard {
            inst: VkInstance,
            dev: VkDevice,
            owns_inst: bool,
            owns_dev: bool,
            destroy_inst: Option<unsafe extern "system" fn(VkInstance, *const c_void)>,
            destroy_dev: Option<unsafe extern "system" fn(VkDevice, *const c_void)>,
        }
        impl Drop for OwnedVkGuard {
            fn drop(&mut self) {
                unsafe {
                    if self.owns_dev && !self.dev.is_null() {
                        if let Some(dd) = self.destroy_dev {
                            dd(self.dev, ptr::null());
                        }
                    }
                    if self.owns_inst && !self.inst.is_null() {
                        if let Some(di) = self.destroy_inst {
                            di(self.inst, ptr::null());
                        }
                    }
                }
            }
        }
        // Before `init_guard`: on an error the guard still calls into this library.
        let mut dyn_lib: Option<&'static DynamicLib> = None;
        let mut init_guard = OwnedVkGuard {
            inst: ptr::null_mut(),
            dev: ptr::null_mut(),
            owns_inst: false,
            owns_dev: false,
            destroy_inst: None,
            destroy_dev: None,
        };

        // 1. Resolve vkGetInstanceProcAddr (from VulkanInit or dynamic platform loader).
        let gipa: PFN_vkGetInstanceProcAddr = if let Some(i) = init {
            if !i.get_instance_proc_addr.is_null() {
                std::mem::transmute(i.get_instance_proc_addr)
            } else {
                let lib = DynamicLib::load_vulkan()
                    .ok_or_else(|| "Failed to load platform Vulkan loader library".to_string())?;
                let p = lib.get_symbol(c"vkGetInstanceProcAddr");
                if p.is_null() {
                    return Err("vkGetInstanceProcAddr not found in Vulkan loader".to_string());
                }
                dyn_lib = Some(lib);
                std::mem::transmute(p)
            }
        } else {
            let lib = DynamicLib::load_vulkan()
                .ok_or_else(|| "Failed to load platform Vulkan loader library".to_string())?;
            let p = lib.get_symbol(c"vkGetInstanceProcAddr");
            if p.is_null() {
                return Err("vkGetInstanceProcAddr not found in Vulkan loader".to_string());
            }
            dyn_lib = Some(lib);
            std::mem::transmute(p)
        };

        let (instance, physical_device, device, queue, queue_family, owns_instance, owns_device, anisotropy_enabled) =
            if borrow_mode {
                let i = init.unwrap();
                let inst = i.instance as usize as VkInstance;
                let phys = i.physical_device as usize as VkPhysicalDevice;
                let dev = i.device as usize as VkDevice;
                let q = i.graphics_queue as usize as VkQueue;
                (inst, phys, dev, q, i.graphics_queue_family, false, false, false)
            } else {
                // Standalone Vulkan 1.1 instance + device creation.
                let create_instance: unsafe extern "system" fn(
                    *const VkInstanceCreateInfo,
                    *const c_void,
                    *mut VkInstance,
                ) -> VkResult = load_inst_sym(
                    gipa,
                    ptr::null_mut(),
                    dyn_lib,
                    c"vkCreateInstance",
                )?;

                let enum_inst_ext: Option<
                    unsafe extern "system" fn(
                        *const c_char,
                        *mut u32,
                        *mut VkExtensionProperties,
                    ) -> VkResult,
                > = load_inst_sym(
                    gipa,
                    ptr::null_mut(),
                    dyn_lib,
                    c"vkEnumerateInstanceExtensionProperties",
                )
                .ok();

                let mut enable_portability = false;
                let mut has_get_phys_props2 = false;
                if let Some(f) = enum_inst_ext {
                    let mut count = 0u32;
                    if f(ptr::null(), &mut count, ptr::null_mut()) == VK_SUCCESS && count > 0 {
                        let mut exts = vec![std::mem::zeroed::<VkExtensionProperties>(); count as usize];
                        if f(ptr::null(), &mut count, exts.as_mut_ptr()) == VK_SUCCESS {
                            for e in &exts[..count as usize] {
                                let s = CStr::from_ptr(e.extensionName.as_ptr());
                                if s == c"VK_KHR_portability_enumeration" {
                                    enable_portability = true;
                                } else if s == c"VK_KHR_get_physical_device_properties2" {
                                    has_get_phys_props2 = true;
                                }
                            }
                        }
                    }
                }

                let mut inst_exts: Vec<*const c_char> = Vec::new();
                let mut inst_flags: VkFlags = 0;
                let mut added_get_phys_props2 = false;
                if enable_portability {
                    inst_exts.push(c"VK_KHR_portability_enumeration".as_ptr());
                    inst_flags |= VK_INSTANCE_CREATE_ENUMERATE_PORTABILITY_BIT_KHR;
                    if has_get_phys_props2 {
                        inst_exts.push(c"VK_KHR_get_physical_device_properties2".as_ptr());
                        added_get_phys_props2 = true;
                    }
                }

                let mut app_info = VkApplicationInfo {
                    sType: VK_STRUCTURE_TYPE_APPLICATION_INFO,
                    pNext: ptr::null(),
                    pApplicationName: c"p2l-runtime".as_ptr(),
                    applicationVersion: vk_make_version(1, 0, 0),
                    pEngineName: c"p2l-runtime".as_ptr(),
                    engineVersion: vk_make_version(1, 0, 0),
                    apiVersion: vk_make_version(1, 1, 0),
                };
                let mut inst_ci = VkInstanceCreateInfo {
                    sType: VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
                    pNext: ptr::null(),
                    flags: inst_flags,
                    pApplicationInfo: &app_info,
                    enabledLayerCount: 0,
                    ppEnabledLayerNames: ptr::null(),
                    enabledExtensionCount: inst_exts.len() as u32,
                    ppEnabledExtensionNames: if inst_exts.is_empty() {
                        ptr::null()
                    } else {
                        inst_exts.as_ptr()
                    },
                };
                let mut inst: VkInstance = ptr::null_mut();
                let mut res = create_instance(&inst_ci, ptr::null(), &mut inst);
                if res == VK_ERROR_INCOMPATIBLE_DRIVER {
                    app_info.apiVersion = vk_make_version(1, 0, 0);
                    if has_get_phys_props2 && !added_get_phys_props2 {
                        inst_exts.push(c"VK_KHR_get_physical_device_properties2".as_ptr());
                    }
                    inst_ci.pApplicationInfo = &app_info;
                    inst_ci.enabledExtensionCount = inst_exts.len() as u32;
                    inst_ci.ppEnabledExtensionNames = if inst_exts.is_empty() {
                        ptr::null()
                    } else {
                        inst_exts.as_ptr()
                    };
                    res = create_instance(&inst_ci, ptr::null(), &mut inst);
                }
                if res != VK_SUCCESS || inst.is_null() {
                    return Err(format!("vkCreateInstance failed (VkResult={res})"));
                }

                init_guard.inst = inst;
                init_guard.owns_inst = true;
                init_guard.destroy_inst =
                    load_inst_sym(gipa, inst, dyn_lib, c"vkDestroyInstance").ok();
                if init_guard.destroy_inst.is_none() {
                    return Err("Failed to load Vulkan instance symbol `vkDestroyInstance`".to_string());
                }

                let enum_phys: unsafe extern "system" fn(
                    VkInstance,
                    *mut u32,
                    *mut VkPhysicalDevice,
                ) -> VkResult = load_inst_sym(
                    gipa,
                    inst,
                    dyn_lib,
                    c"vkEnumeratePhysicalDevices",
                )?;
                let get_props: unsafe extern "system" fn(
                    VkPhysicalDevice,
                    *mut VkPhysicalDeviceProperties,
                ) = load_inst_sym(
                    gipa,
                    inst,
                    dyn_lib,
                    c"vkGetPhysicalDeviceProperties",
                )?;
                let get_feats: unsafe extern "system" fn(
                    VkPhysicalDevice,
                    *mut VkPhysicalDeviceFeatures,
                ) = load_inst_sym(
                    gipa,
                    inst,
                    dyn_lib,
                    c"vkGetPhysicalDeviceFeatures",
                )?;
                let get_qfams: unsafe extern "system" fn(
                    VkPhysicalDevice,
                    *mut u32,
                    *mut VkQueueFamilyProperties,
                ) = load_inst_sym(
                    gipa,
                    inst,
                    dyn_lib,
                    c"vkGetPhysicalDeviceQueueFamilyProperties",
                )?;
                let enum_dev_ext: unsafe extern "system" fn(
                    VkPhysicalDevice,
                    *const c_char,
                    *mut u32,
                    *mut VkExtensionProperties,
                ) -> VkResult = load_inst_sym(
                    gipa,
                    inst,
                    dyn_lib,
                    c"vkEnumerateDeviceExtensionProperties",
                )?;
                let create_device: unsafe extern "system" fn(
                    VkPhysicalDevice,
                    *const VkDeviceCreateInfo,
                    *const c_void,
                    *mut VkDevice,
                ) -> VkResult = load_inst_sym(gipa, inst, dyn_lib, c"vkCreateDevice")?;

                let mut pd_count = 0u32;
                if enum_phys(inst, &mut pd_count, ptr::null_mut()) != VK_SUCCESS || pd_count == 0 {
                    return Err("No Vulkan physical devices found".to_string());
                }
                let mut pds = vec![ptr::null_mut(); pd_count as usize];
                if enum_phys(inst, &mut pd_count, pds.as_mut_ptr()) != VK_SUCCESS {
                    return Err("vkEnumeratePhysicalDevices failed".to_string());
                }

                let get_mem_props: Option<
                    unsafe extern "system" fn(
                        VkPhysicalDevice,
                        *mut VkPhysicalDeviceMemoryProperties,
                    ),
                > = load_inst_sym(
                    gipa,
                    inst,
                    dyn_lib,
                    c"vkGetPhysicalDeviceMemoryProperties",
                )
                .ok();
                let mut candidates: Vec<(i32, u32, u64, VkPhysicalDevice, u32)> = Vec::new();
                for &pd in &pds[..pd_count as usize] {
                    if pd.is_null() {
                        continue;
                    }
                    let mut q_count = 0u32;
                    get_qfams(pd, &mut q_count, ptr::null_mut());
                    if q_count == 0 {
                        continue;
                    }
                    let mut qprops = vec![std::mem::zeroed::<VkQueueFamilyProperties>(); q_count as usize];
                    get_qfams(pd, &mut q_count, qprops.as_mut_ptr());
                    let Some(gfx_idx) = qprops[..q_count as usize]
                        .iter()
                        .position(|q| q.queueCount > 0 && (q.queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0)
                    else {
                        continue;
                    };
                    let mut props = std::mem::zeroed::<VkPhysicalDeviceProperties>();
                    get_props(pd, &mut props);
                    let score = match props.deviceType {
                        VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU => 1000,
                        VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU => 500,
                        VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU => 200,
                        VK_PHYSICAL_DEVICE_TYPE_CPU => 100,
                        _ => 50,
                    };
                    let mut vram: u64 = 0;
                    if let Some(gmp) = get_mem_props {
                        let mut mp = std::mem::zeroed::<VkPhysicalDeviceMemoryProperties>();
                        gmp(pd, &mut mp);
                        for h in &mp.memoryHeaps[..(mp.memoryHeapCount as usize).min(16)] {
                            if (h.flags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0 {
                                vram = vram.saturating_add(h.size);
                            }
                        }
                    }
                    let api_tier = if props.apiVersion >= vk_make_version(1, 1, 0) { 1 } else { 0 };
                    candidates.push((score, api_tier, vram, pd, gfx_idx as u32));
                }
                if candidates.is_empty() {
                    return Err("No graphics-capable Vulkan physical device found".to_string());
                }
                candidates.sort_by(|a, b| (b.0, b.1, b.2).cmp(&(a.0, a.1, a.2)));

                let gdpa: PFN_vkGetDeviceProcAddr =
                    load_inst_sym(gipa, inst, dyn_lib, c"vkGetDeviceProcAddr")?;
                let mut created: Option<(VkPhysicalDevice, VkDevice, VkQueue, u32, bool)> = None;
                let mut last_err = String::new();
                for (_, _, _, phys, qfam) in candidates {
                    // Enable VK_KHR_portability_subset if advertised (required on MoltenVK).
                    let mut dev_exts: Vec<*const c_char> = Vec::new();
                    let mut ext_count = 0u32;
                    if enum_dev_ext(phys, ptr::null(), &mut ext_count, ptr::null_mut()) == VK_SUCCESS
                        && ext_count > 0
                    {
                        let mut exts = vec![std::mem::zeroed::<VkExtensionProperties>(); ext_count as usize];
                        if enum_dev_ext(phys, ptr::null(), &mut ext_count, exts.as_mut_ptr()) == VK_SUCCESS {
                            for e in &exts[..ext_count as usize] {
                                let s = CStr::from_ptr(e.extensionName.as_ptr());
                                if s == c"VK_KHR_portability_subset" {
                                    dev_exts.push(c"VK_KHR_portability_subset".as_ptr());
                                    break;
                                }
                            }
                        }
                    }

                    let mut supported_feats = std::mem::zeroed::<VkPhysicalDeviceFeatures>();
                    get_feats(phys, &mut supported_feats);
                    let mut enabled_feats = std::mem::zeroed::<VkPhysicalDeviceFeatures>();
                    let aniso_on = supported_feats.bits[FEAT_SAMPLER_ANISOTROPY] != VK_FALSE;
                    if aniso_on {
                        enabled_feats.bits[FEAT_SAMPLER_ANISOTROPY] = VK_TRUE;
                    }

                    let prio = 1.0f32;
                    let qci = VkDeviceQueueCreateInfo {
                        sType: VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
                        pNext: ptr::null(),
                        flags: 0,
                        queueFamilyIndex: qfam,
                        queueCount: 1,
                        pQueuePriorities: &prio,
                    };
                    let dci = VkDeviceCreateInfo {
                        sType: VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
                        pNext: ptr::null(),
                        flags: 0,
                        queueCreateInfoCount: 1,
                        pQueueCreateInfos: &qci,
                        enabledLayerCount: 0,
                        ppEnabledLayerNames: ptr::null(),
                        enabledExtensionCount: dev_exts.len() as u32,
                        ppEnabledExtensionNames: if dev_exts.is_empty() {
                            ptr::null()
                        } else {
                            dev_exts.as_ptr()
                        },
                        pEnabledFeatures: &enabled_feats,
                    };
                    let mut dev: VkDevice = ptr::null_mut();
                    let dres = create_device(phys, &dci, ptr::null(), &mut dev);
                    if dres != VK_SUCCESS || dev.is_null() {
                        last_err = format!("vkCreateDevice failed (VkResult={dres})");
                        continue;
                    }
                    let destroy_dev: Option<unsafe extern "system" fn(VkDevice, *const c_void)> =
                        load_dev_sym(gdpa, gipa, inst, dev, c"vkDestroyDevice").ok();
                    let Ok(get_queue) = load_dev_sym::<
                        unsafe extern "system" fn(VkDevice, u32, u32, *mut VkQueue),
                    >(gdpa, gipa, inst, dev, c"vkGetDeviceQueue")
                    else {
                        if let Some(dd) = destroy_dev {
                            dd(dev, ptr::null());
                        }
                        last_err = "Failed to resolve vkGetDeviceQueue".to_string();
                        continue;
                    };
                    let mut q: VkQueue = ptr::null_mut();
                    get_queue(dev, qfam, 0, &mut q);
                    if q.is_null() {
                        if let Some(dd) = destroy_dev {
                            dd(dev, ptr::null());
                        }
                        last_err = "vkGetDeviceQueue returned null queue".to_string();
                        continue;
                    }
                    init_guard.dev = dev;
                    init_guard.owns_dev = true;
                    init_guard.destroy_dev = destroy_dev;
                    created = Some((phys, dev, q, qfam, aniso_on));
                    break;
                }
                let Some((phys, dev, q, qfam, aniso_on)) = created else {
                    return Err(if last_err.is_empty() {
                        "No usable Vulkan device could be created".to_string()
                    } else {
                        last_err
                    });
                };

                (inst, phys, dev, q, qfam, true, true, aniso_on)
            };

        // 2. Load instance & device function tables.
        if borrow_mode && instance.is_null() && dyn_lib.is_none() {
            dyn_lib = DynamicLib::load_vulkan();
        }
        let inst_fns = VkInstanceFns {
            get_instance_proc_addr: gipa,
            destroy_instance: load_inst_sym(gipa, instance, dyn_lib, c"vkDestroyInstance")
                .ok(),
            get_physical_device_properties: load_inst_sym(
                gipa,
                instance,
                dyn_lib,
                c"vkGetPhysicalDeviceProperties",
            )?,
            get_physical_device_memory_properties: load_inst_sym(
                gipa,
                instance,
                dyn_lib,
                c"vkGetPhysicalDeviceMemoryProperties",
            )?,
            get_physical_device_format_properties: load_inst_sym(
                gipa,
                instance,
                dyn_lib,
                c"vkGetPhysicalDeviceFormatProperties",
            )?,
            get_physical_device_image_format_properties: load_inst_sym(
                gipa,
                instance,
                dyn_lib,
                c"vkGetPhysicalDeviceImageFormatProperties",
            )
            .ok(),
        };

        let gdpa: PFN_vkGetDeviceProcAddr =
            load_inst_sym(gipa, instance, dyn_lib, c"vkGetDeviceProcAddr")?;

        macro_rules! dev_fn {
            ($name:literal) => {
                load_dev_sym(gdpa, gipa, instance, device, $name)?
            };
        }

        let dev_fns = VkDeviceFns {
            destroy_device: dev_fn!(c"vkDestroyDevice"),
            queue_submit: dev_fn!(c"vkQueueSubmit"),
            queue_wait_idle: dev_fn!(c"vkQueueWaitIdle"),
            allocate_memory: dev_fn!(c"vkAllocateMemory"),
            free_memory: dev_fn!(c"vkFreeMemory"),
            map_memory: dev_fn!(c"vkMapMemory"),
            unmap_memory: dev_fn!(c"vkUnmapMemory"),
            create_buffer: dev_fn!(c"vkCreateBuffer"),
            destroy_buffer: dev_fn!(c"vkDestroyBuffer"),
            get_buffer_memory_requirements: dev_fn!(c"vkGetBufferMemoryRequirements"),
            bind_buffer_memory: dev_fn!(c"vkBindBufferMemory"),
            create_image: dev_fn!(c"vkCreateImage"),
            destroy_image: dev_fn!(c"vkDestroyImage"),
            get_image_memory_requirements: dev_fn!(c"vkGetImageMemoryRequirements"),
            bind_image_memory: dev_fn!(c"vkBindImageMemory"),
            create_image_view: dev_fn!(c"vkCreateImageView"),
            destroy_image_view: dev_fn!(c"vkDestroyImageView"),
            create_sampler: dev_fn!(c"vkCreateSampler"),
            destroy_sampler: dev_fn!(c"vkDestroySampler"),
            create_shader_module: dev_fn!(c"vkCreateShaderModule"),
            destroy_shader_module: dev_fn!(c"vkDestroyShaderModule"),
            create_descriptor_set_layout: dev_fn!(c"vkCreateDescriptorSetLayout"),
            destroy_descriptor_set_layout: dev_fn!(c"vkDestroyDescriptorSetLayout"),
            create_descriptor_pool: dev_fn!(c"vkCreateDescriptorPool"),
            destroy_descriptor_pool: dev_fn!(c"vkDestroyDescriptorPool"),
            reset_descriptor_pool: dev_fn!(c"vkResetDescriptorPool"),
            allocate_descriptor_sets: dev_fn!(c"vkAllocateDescriptorSets"),
            update_descriptor_sets: dev_fn!(c"vkUpdateDescriptorSets"),
            create_pipeline_layout: dev_fn!(c"vkCreatePipelineLayout"),
            destroy_pipeline_layout: dev_fn!(c"vkDestroyPipelineLayout"),
            create_render_pass: dev_fn!(c"vkCreateRenderPass"),
            destroy_render_pass: dev_fn!(c"vkDestroyRenderPass"),
            create_framebuffer: dev_fn!(c"vkCreateFramebuffer"),
            destroy_framebuffer: dev_fn!(c"vkDestroyFramebuffer"),
            create_graphics_pipelines: dev_fn!(c"vkCreateGraphicsPipelines"),
            destroy_pipeline: dev_fn!(c"vkDestroyPipeline"),
            create_command_pool: dev_fn!(c"vkCreateCommandPool"),
            destroy_command_pool: dev_fn!(c"vkDestroyCommandPool"),
            reset_command_pool: dev_fn!(c"vkResetCommandPool"),
            allocate_command_buffers: dev_fn!(c"vkAllocateCommandBuffers"),
            free_command_buffers: dev_fn!(c"vkFreeCommandBuffers"),
            begin_command_buffer: dev_fn!(c"vkBeginCommandBuffer"),
            end_command_buffer: dev_fn!(c"vkEndCommandBuffer"),
            create_fence: dev_fn!(c"vkCreateFence"),
            destroy_fence: dev_fn!(c"vkDestroyFence"),
            reset_fences: dev_fn!(c"vkResetFences"),
            get_fence_status: dev_fn!(c"vkGetFenceStatus"),
            wait_for_fences: dev_fn!(c"vkWaitForFences"),
            cmd_pipeline_barrier: dev_fn!(c"vkCmdPipelineBarrier"),
            cmd_begin_render_pass: dev_fn!(c"vkCmdBeginRenderPass"),
            cmd_end_render_pass: dev_fn!(c"vkCmdEndRenderPass"),
            cmd_clear_attachments: dev_fn!(c"vkCmdClearAttachments"),
            cmd_clear_color_image: dev_fn!(c"vkCmdClearColorImage"),
            cmd_bind_pipeline: dev_fn!(c"vkCmdBindPipeline"),
            cmd_set_viewport: dev_fn!(c"vkCmdSetViewport"),
            cmd_set_scissor: dev_fn!(c"vkCmdSetScissor"),
            cmd_bind_descriptor_sets: dev_fn!(c"vkCmdBindDescriptorSets"),
            cmd_bind_vertex_buffers: dev_fn!(c"vkCmdBindVertexBuffers"),
            cmd_bind_index_buffer: dev_fn!(c"vkCmdBindIndexBuffer"),
            cmd_draw: dev_fn!(c"vkCmdDraw"),
            cmd_draw_indexed: dev_fn!(c"vkCmdDrawIndexed"),
            cmd_copy_buffer_to_image: dev_fn!(c"vkCmdCopyBufferToImage"),
            cmd_copy_image_to_buffer: dev_fn!(c"vkCmdCopyImageToBuffer"),
            cmd_copy_image: dev_fn!(c"vkCmdCopyImage"),
            cmd_resolve_image: dev_fn!(c"vkCmdResolveImage"),
        };

        // 3. Query physical device properties, memory properties, and supported formats.
        let mut props = std::mem::zeroed::<VkPhysicalDeviceProperties>();
        (inst_fns.get_physical_device_properties)(physical_device, &mut props);
        let adapter_name = cstr_from_buf(&props.deviceName);
        let limits = props.limits;

        let mut mem_props = std::mem::zeroed::<VkPhysicalDeviceMemoryProperties>();
        (inst_fns.get_physical_device_memory_properties)(physical_device, &mut mem_props);

        // Prefer VK_FORMAT_B8G8R8A8_UNORM; fall back to VK_FORMAT_R8G8B8A8_UNORM only if unsupported.
        let needed_color_feats = VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT
            | VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT
            | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT
            | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT
            | VK_FORMAT_FEATURE_TRANSFER_SRC_BIT
            | VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
        let mut bgra_fp = std::mem::zeroed::<VkFormatProperties>();
        (inst_fns.get_physical_device_format_properties)(
            physical_device,
            VK_FORMAT_B8G8R8A8_UNORM,
            &mut bgra_fp,
        );
        let color_format = if (bgra_fp.optimalTilingFeatures & needed_color_feats) == needed_color_feats {
            VK_FORMAT_B8G8R8A8_UNORM
        } else {
            VK_FORMAT_R8G8B8A8_UNORM
        };

        // Probe stencil-capable depth/stencil format.
        let mut stencil_format = 0u32;
        let mut stencil_aspect = VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT;
        for &(fmt, aspect) in &[
            (VK_FORMAT_D24_UNORM_S8_UINT, VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT),
            (VK_FORMAT_D32_SFLOAT_S8_UINT, VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT),
            (VK_FORMAT_D16_UNORM_S8_UINT, VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT),
            (VK_FORMAT_S8_UINT, VK_IMAGE_ASPECT_STENCIL_BIT),
        ] {
            let mut fp = std::mem::zeroed::<VkFormatProperties>();
            (inst_fns.get_physical_device_format_properties)(physical_device, fmt, &mut fp);
            if (fp.optimalTilingFeatures & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) != 0 {
                stencil_format = fmt;
                stencil_aspect = aspect;
                break;
            }
        }
        if stencil_format == 0 {
            return Err("No stencil-capable Vulkan depth/stencil format found".to_string());
        }

        let ubo_align = (limits.minUniformBufferOffsetAlignment as usize).max(16);

        // Transfer ownership of instance/device from `init_guard` to `VulkanBackend`.
        init_guard.owns_dev = false;
        init_guard.owns_inst = false;

        let mut backend = Self {
            _lib: dyn_lib,
            inst_fns,
            dev_fns,
            instance,
            physical_device,
            device,
            queue,
            queue_family,
            owns_instance,
            owns_device,
            adapter_name,
            mem_props,
            limits,
            anisotropy_enabled,
            color_format,
            stencil_format,
            stencil_aspect,
            ubo_align,
            desc_set_layout: 0,
            pipeline_layout: 0,
            samplers: [0; 6],
            dummy_tex: VkImageAlloc::default(),
            sm_mesh_vs: 0,
            sm_mesh_fs: 0,
            sm_full_vs: 0,
            sm_comp_fs: 0,
            sm_line_vs: 0,
            sm_line_fs: 0,
            sm_point_vs: 0,
            sm_point_fs: 0,
            sm_down_fs: 0,
            render_passes: HashMap::new(),
            pipelines: HashMap::new(),
            frames: Vec::with_capacity(MAX_FRAMES_IN_FLIGHT),
            frame_cursor: 0,
            upload_pool: 0,
            pending_uploads: VecDeque::new(),
            next_seq: 1,
            completed_seq: 0,
            retired: VecDeque::new(),
            host_slabs: HostSlabPool::default(),
            readback_buf: VkBufferAlloc::default(),
            device_lost: false,
            layers: Vec::new(),
            mask_offscreen: None,
            snapshot_img: None,
            next_tex_id: 1,
            textures: HashMap::new(),
            meshes: HashMap::new(),
        };

        backend.init_shared_resources()?;
        Ok(backend)
    }

    unsafe fn init_shared_resources(&mut self) -> Result<(), String> {
        // Descriptor set layout:
        //   binding 0: UNIFORM_BUFFER_DYNAMIC (VERTEX | FRAGMENT)
        //   binding 1..3: SAMPLED_IMAGE (FRAGMENT) -> tex0, tex1, tex2
        //   binding 4..5: SAMPLER (FRAGMENT) -> samp0, sampLinear
        let bindings = [
            VkDescriptorSetLayoutBinding {
                binding: 0,
                descriptorType: VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC,
                descriptorCount: 1,
                stageFlags: VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT,
                pImmutableSamplers: ptr::null(),
            },
            VkDescriptorSetLayoutBinding {
                binding: 1,
                descriptorType: VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
                descriptorCount: 1,
                stageFlags: VK_SHADER_STAGE_FRAGMENT_BIT,
                pImmutableSamplers: ptr::null(),
            },
            VkDescriptorSetLayoutBinding {
                binding: 2,
                descriptorType: VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
                descriptorCount: 1,
                stageFlags: VK_SHADER_STAGE_FRAGMENT_BIT,
                pImmutableSamplers: ptr::null(),
            },
            VkDescriptorSetLayoutBinding {
                binding: 3,
                descriptorType: VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
                descriptorCount: 1,
                stageFlags: VK_SHADER_STAGE_FRAGMENT_BIT,
                pImmutableSamplers: ptr::null(),
            },
            VkDescriptorSetLayoutBinding {
                binding: 4,
                descriptorType: VK_DESCRIPTOR_TYPE_SAMPLER,
                descriptorCount: 1,
                stageFlags: VK_SHADER_STAGE_FRAGMENT_BIT,
                pImmutableSamplers: ptr::null(),
            },
            VkDescriptorSetLayoutBinding {
                binding: 5,
                descriptorType: VK_DESCRIPTOR_TYPE_SAMPLER,
                descriptorCount: 1,
                stageFlags: VK_SHADER_STAGE_FRAGMENT_BIT,
                pImmutableSamplers: ptr::null(),
            },
        ];
        let dsl_ci = VkDescriptorSetLayoutCreateInfo {
            sType: VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            bindingCount: bindings.len() as u32,
            pBindings: bindings.as_ptr(),
        };
        let res = (self.dev_fns.create_descriptor_set_layout)(
            self.device,
            &dsl_ci,
            ptr::null(),
            &mut self.desc_set_layout,
        );
        if res != VK_SUCCESS {
            return Err(format!("vkCreateDescriptorSetLayout failed ({res})"));
        }

        let pl_ci = VkPipelineLayoutCreateInfo {
            sType: VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            setLayoutCount: 1,
            pSetLayouts: &self.desc_set_layout,
            pushConstantRangeCount: 0,
            pPushConstantRanges: ptr::null(),
        };
        let res = (self.dev_fns.create_pipeline_layout)(
            self.device,
            &pl_ci,
            ptr::null(),
            &mut self.pipeline_layout,
        );
        if res != VK_SUCCESS {
            return Err(format!("vkCreatePipelineLayout failed ({res})"));
        }

        // Create 6 samplers: nearest, bilinear, trilinear, aniso 4x/8x/16x.
        let max_aniso_hw = self.limits.maxSamplerAnisotropy.max(1.0);
        let sampler_specs: [(u32, u32, f32, f32); 6] = [
            (VK_FILTER_NEAREST, VK_SAMPLER_MIPMAP_MODE_NEAREST, 0.0, 0.0),
            (VK_FILTER_LINEAR, VK_SAMPLER_MIPMAP_MODE_NEAREST, 0.0, 0.0),
            (VK_FILTER_LINEAR, VK_SAMPLER_MIPMAP_MODE_LINEAR, VK_LOD_CLAMP_NONE, 0.0),
            (VK_FILTER_LINEAR, VK_SAMPLER_MIPMAP_MODE_LINEAR, VK_LOD_CLAMP_NONE, 4.0),
            (VK_FILTER_LINEAR, VK_SAMPLER_MIPMAP_MODE_LINEAR, VK_LOD_CLAMP_NONE, 8.0),
            (VK_FILTER_LINEAR, VK_SAMPLER_MIPMAP_MODE_LINEAR, VK_LOD_CLAMP_NONE, 16.0),
        ];
        for (idx, &(flt, mip_mode, max_lod, aniso)) in sampler_specs.iter().enumerate() {
            let use_aniso = self.anisotropy_enabled && aniso > 1.0 && max_aniso_hw >= 2.0;
            let sci = VkSamplerCreateInfo {
                sType: VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO,
                pNext: ptr::null(),
                flags: 0,
                magFilter: flt,
                minFilter: flt,
                mipmapMode: mip_mode,
                addressModeU: VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
                addressModeV: VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
                addressModeW: VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
                mipLodBias: 0.0,
                anisotropyEnable: if use_aniso { VK_TRUE } else { VK_FALSE },
                maxAnisotropy: if use_aniso { aniso.min(max_aniso_hw) } else { 1.0 },
                compareEnable: VK_FALSE,
                compareOp: VK_COMPARE_OP_ALWAYS,
                minLod: 0.0,
                maxLod: max_lod,
                borderColor: 0,
                unnormalizedCoordinates: VK_FALSE,
            };
            let r = (self.dev_fns.create_sampler)(
                self.device,
                &sci,
                ptr::null(),
                &mut self.samplers[idx],
            );
            if r != VK_SUCCESS {
                return Err(format!("vkCreateSampler[{idx}] failed ({r})"));
            }
        }

        // Shader modules
        self.sm_mesh_vs = self.create_shader_module(SPV_MESH_VS)?;
        self.sm_mesh_fs = self.create_shader_module(SPV_MESH_FS)?;
        self.sm_full_vs = self.create_shader_module(SPV_FULLSCREEN_VS)?;
        self.sm_comp_fs = self.create_shader_module(SPV_COMPOSITE_FS)?;
        self.sm_line_vs = self.create_shader_module(SPV_LINE_VS)?;
        self.sm_line_fs = self.create_shader_module(SPV_LINE_FS)?;
        self.sm_point_vs = self.create_shader_module(SPV_POINT_VS)?;
        self.sm_point_fs = self.create_shader_module(SPV_POINT_FS)?;
        self.sm_down_fs = self.create_shader_module(SPV_DOWNSAMPLE_FS)?;

        // Upload command pool
        let up_cp_ci = VkCommandPoolCreateInfo {
            sType: VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
            pNext: ptr::null(),
            flags: VK_COMMAND_POOL_CREATE_TRANSIENT_BIT | VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
            queueFamilyIndex: self.queue_family,
        };
        let r = (self.dev_fns.create_command_pool)(
            self.device,
            &up_cp_ci,
            ptr::null(),
            &mut self.upload_pool,
        );
        if r != VK_SUCCESS {
            return Err(format!("vkCreateCommandPool(upload) failed ({r})"));
        }

        // Per-frame execution slots
        for _ in 0..MAX_FRAMES_IN_FLIGHT {
            let cp_ci = VkCommandPoolCreateInfo {
                sType: VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
                pNext: ptr::null(),
                flags: VK_COMMAND_POOL_CREATE_TRANSIENT_BIT,
                queueFamilyIndex: self.queue_family,
            };
            let mut cmd_pool: VkCommandPool = 0;
            let r = (self.dev_fns.create_command_pool)(self.device, &cp_ci, ptr::null(), &mut cmd_pool);
            if r != VK_SUCCESS {
                return Err(format!("vkCreateCommandPool(frame) failed ({r})"));
            }
            let cb_ai = VkCommandBufferAllocateInfo {
                sType: VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
                pNext: ptr::null(),
                commandPool: cmd_pool,
                level: VK_COMMAND_BUFFER_LEVEL_PRIMARY,
                commandBufferCount: 1,
            };
            let mut cmd_buf: VkCommandBuffer = ptr::null_mut();
            let r = (self.dev_fns.allocate_command_buffers)(self.device, &cb_ai, &mut cmd_buf);
            if r != VK_SUCCESS {
                (self.dev_fns.destroy_command_pool)(self.device, cmd_pool, ptr::null());
                return Err(format!("vkAllocateCommandBuffers failed ({r})"));
            }
            let f_ci = VkFenceCreateInfo {
                sType: VK_STRUCTURE_TYPE_FENCE_CREATE_INFO,
                pNext: ptr::null(),
                flags: VK_FENCE_CREATE_SIGNALED_BIT,
            };
            let mut fence: VkFence = 0;
            let r = (self.dev_fns.create_fence)(self.device, &f_ci, ptr::null(), &mut fence);
            if r != VK_SUCCESS {
                (self.dev_fns.destroy_command_pool)(self.device, cmd_pool, ptr::null());
                return Err(format!("vkCreateFence failed ({r})"));
            }
            let desc_pool = match self.create_descriptor_pool_chunk() {
                Ok(p) => p,
                Err(e) => {
                    (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
                    (self.dev_fns.destroy_command_pool)(self.device, cmd_pool, ptr::null());
                    return Err(e);
                }
            };
            let Some(mut ubo_buf) =
                self.create_host_buffer(512 * 1024, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT)
            else {
                (self.dev_fns.destroy_descriptor_pool)(self.device, desc_pool, ptr::null());
                (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
                (self.dev_fns.destroy_command_pool)(self.device, cmd_pool, ptr::null());
                return Err("Failed to create Vulkan uniform ring buffer".to_string());
            };
            let Some(vtx_buf) = self.create_host_buffer(
                2 * 1024 * 1024,
                VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_INDEX_BUFFER_BIT,
            ) else {
                self.destroy_buffer_alloc(&mut ubo_buf);
                (self.dev_fns.destroy_descriptor_pool)(self.device, desc_pool, ptr::null());
                (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
                (self.dev_fns.destroy_command_pool)(self.device, cmd_pool, ptr::null());
                return Err("Failed to create Vulkan transient vertex/index buffer".to_string());
            };
            self.frames.push(FrameSlot {
                cmd_pool,
                cmd_buf,
                fence,
                submitted: false,
                submit_seq: 0,
                desc_pools: vec![desc_pool],
                active_desc_pool: 0,
                desc_cache: HashMap::new(),
                ubo_buf,
                ubo_cursor: 0,
                vtx_buf,
                vtx_cursor: 0,
                old_buffers: Vec::new(),
            });
        }

        // Create 1x1 transparent dummy texture transitioned to SHADER_READ_ONLY_OPTIMAL.
        let mut dummy = self
            .create_image_alloc(
                1,
                1,
                1,
                1,
                self.color_format,
                VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                VK_IMAGE_ASPECT_COLOR_BIT,
            )
            .ok_or_else(|| "Failed to create 1x1 Vulkan dummy texture".to_string())?;
        let zero_px = [0u8; 4];
        if !self.upload_image_mips_sync(&mut dummy, &[MipLevel { width: 1, height: 1, bgra_premul: &zero_px }]) {
            self.destroy_image_alloc(&mut dummy);
            return Err("Failed to initialize 1x1 Vulkan dummy texture".to_string());
        }
        self.dummy_tex = dummy;

        Ok(())
    }

    unsafe fn create_shader_module(&self, bytes: &[u8]) -> Result<VkShaderModule, String> {
        if bytes.is_empty() || bytes.len() % 4 != 0 {
            return Err("Invalid SPIR-V shader byte length".to_string());
        }
        let words: Vec<u32> = bytes
            .chunks_exact(4)
            .map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]]))
            .collect();
        let ci = VkShaderModuleCreateInfo {
            sType: VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            codeSize: words.len() * 4,
            pCode: words.as_ptr(),
        };
        let mut module: VkShaderModule = 0;
        let r = (self.dev_fns.create_shader_module)(self.device, &ci, ptr::null(), &mut module);
        if r != VK_SUCCESS || module == 0 {
            return Err(format!("vkCreateShaderModule failed ({r})"));
        }
        Ok(module)
    }

    unsafe fn create_descriptor_pool_chunk(&self) -> Result<VkDescriptorPool, String> {
        let sizes = [
            VkDescriptorPoolSize {
                typ: VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC,
                descriptorCount: DESC_POOL_MAX_SETS,
            },
            VkDescriptorPoolSize {
                typ: VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
                descriptorCount: DESC_POOL_MAX_SETS * 3,
            },
            VkDescriptorPoolSize {
                typ: VK_DESCRIPTOR_TYPE_SAMPLER,
                descriptorCount: DESC_POOL_MAX_SETS * 2,
            },
        ];
        let ci = VkDescriptorPoolCreateInfo {
            sType: VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            maxSets: DESC_POOL_MAX_SETS,
            poolSizeCount: sizes.len() as u32,
            pPoolSizes: sizes.as_ptr(),
        };
        let mut pool: VkDescriptorPool = 0;
        let r = (self.dev_fns.create_descriptor_pool)(self.device, &ci, ptr::null(), &mut pool);
        if r != VK_SUCCESS || pool == 0 {
            return Err(format!("vkCreateDescriptorPool failed ({r})"));
        }
        Ok(pool)
    }

    fn find_memory_type(&self, type_bits: u32, required: VkFlags, preferred: VkFlags) -> Option<u32> {
        let count = self.mem_props.memoryTypeCount.min(32);
        // Pass 1: required | preferred
        for i in 0..count {
            if (type_bits & (1u32 << i)) != 0 {
                let flags = self.mem_props.memoryTypes[i as usize].propertyFlags;
                if (flags & (required | preferred)) == (required | preferred) {
                    return Some(i);
                }
            }
        }
        // Pass 2: required only
        for i in 0..count {
            if (type_bits & (1u32 << i)) != 0 {
                let flags = self.mem_props.memoryTypes[i as usize].propertyFlags;
                if (flags & required) == required {
                    return Some(i);
                }
            }
        }
        None
    }

    #[inline]
    fn note_vk_result(&mut self, res: VkResult) -> VkResult {
        if res == VK_ERROR_DEVICE_LOST {
            self.device_lost = true;
        }
        res
    }

    #[inline]
    fn check_vk(&mut self, res: VkResult) -> bool {
        self.note_vk_result(res) == VK_SUCCESS
    }

    unsafe fn create_host_buffer_with_pref(
        &mut self,
        size: usize,
        usage: VkFlags,
        preferred: VkFlags,
        use_slab: bool,
    ) -> Option<VkBufferAlloc> {
        let cap = size.max(256);
        let bci = VkBufferCreateInfo {
            sType: VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            size: cap as VkDeviceSize,
            usage,
            sharingMode: VK_SHARING_MODE_EXCLUSIVE,
            queueFamilyIndexCount: 0,
            pQueueFamilyIndices: ptr::null(),
        };
        let mut buffer: VkBuffer = 0;
        let r = (self.dev_fns.create_buffer)(self.device, &bci, ptr::null(), &mut buffer);
        if !self.check_vk(r) || buffer == 0 {
            return None;
        }
        let mut req = std::mem::zeroed::<VkMemoryRequirements>();
        (self.dev_fns.get_buffer_memory_requirements)(self.device, buffer, &mut req);
        let Some(primary_mem_idx) = self.find_memory_type(
            req.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
            preferred,
        ) else {
            (self.dev_fns.destroy_buffer)(self.device, buffer, ptr::null());
            return None;
        };
        // On discrete GPUs without Resizable BAR, DEVICE_LOCAL | HOST_VISIBLE is a small 256 MiB
        // aperture. If allocating in it fails with OUT_OF_DEVICE_MEMORY, fall back to system-RAM
        // HOST_VISIBLE | HOST_COHERENT memory (without DEVICE_LOCAL).
        let fallback_mem_idx = if (preferred & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0 {
            let mut found = None;
            for i in 0..(self.mem_props.memoryTypeCount as usize).min(32) {
                if (req.memoryTypeBits & (1u32 << i)) == 0 || i as u32 == primary_mem_idx {
                    continue;
                }
                let f = self.mem_props.memoryTypes[i].propertyFlags;
                let required =
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
                if (f & required) == required && (f & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) == 0 {
                    found = Some(i as u32);
                    break;
                }
            }
            found
        } else {
            None
        };

        let mem_candidates = [Some(primary_mem_idx), fallback_mem_idx];
        for mem_idx in mem_candidates.into_iter().flatten() {
            if use_slab && req.size <= HOST_SLAB_MAX_ALLOC {
                match self.host_slabs.alloc(
                    self.device,
                    &self.dev_fns,
                    mem_idx,
                    req.size,
                    req.alignment,
                ) {
                    Ok((handle, slab_mem, offset, mapped)) => {
                        let br =
                            (self.dev_fns.bind_buffer_memory)(self.device, buffer, slab_mem, offset);
                        if !self.check_vk(br) {
                            if let Some((sid, off, sz)) = handle.slab {
                                self.host_slabs.free(self.device, &self.dev_fns, sid, off, sz);
                            }
                            (self.dev_fns.destroy_buffer)(self.device, buffer, ptr::null());
                            return None;
                        }
                        return Some(VkBufferAlloc {
                            buffer,
                            mem: handle,
                            capacity: cap,
                            mapped,
                        });
                    }
                    Err(VK_ERROR_OUT_OF_DEVICE_MEMORY) => {
                        // Fall through to dedicated exact-size allocation or system-RAM fallback.
                    }
                    Err(er) => {
                        self.note_vk_result(er);
                        (self.dev_fns.destroy_buffer)(self.device, buffer, ptr::null());
                        return None;
                    }
                }
            }

            let mai = VkMemoryAllocateInfo {
                sType: VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                pNext: ptr::null(),
                allocationSize: req.size,
                memoryTypeIndex: mem_idx,
            };
            let mut memory: VkDeviceMemory = 0;
            let ar = (self.dev_fns.allocate_memory)(self.device, &mai, ptr::null(), &mut memory);
            if ar == VK_ERROR_OUT_OF_DEVICE_MEMORY {
                continue;
            }
            if !self.check_vk(ar) || memory == 0 {
                (self.dev_fns.destroy_buffer)(self.device, buffer, ptr::null());
                return None;
            }
            let br = (self.dev_fns.bind_buffer_memory)(self.device, buffer, memory, 0);
            if !self.check_vk(br) {
                (self.dev_fns.free_memory)(self.device, memory, ptr::null());
                (self.dev_fns.destroy_buffer)(self.device, buffer, ptr::null());
                return None;
            }
            let mut mapped: *mut c_void = ptr::null_mut();
            let mr = (self.dev_fns.map_memory)(self.device, memory, 0, VK_WHOLE_SIZE, 0, &mut mapped);
            if !self.check_vk(mr) || mapped.is_null() {
                (self.dev_fns.free_memory)(self.device, memory, ptr::null());
                (self.dev_fns.destroy_buffer)(self.device, buffer, ptr::null());
                return None;
            }
            return Some(VkBufferAlloc {
                buffer,
                mem: HostMemHandle { slab: None, memory },
                capacity: cap,
                mapped: mapped as *mut u8,
            });
        }

        (self.dev_fns.destroy_buffer)(self.device, buffer, ptr::null());
        None
    }

    unsafe fn create_host_buffer(&mut self, size: usize, usage: VkFlags) -> Option<VkBufferAlloc> {
        self.create_host_buffer_with_pref(size, usage, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, true)
    }

    unsafe fn create_staging_buffer(&mut self, size: usize) -> Option<VkBufferAlloc> {
        // Keep transient texture upload staging buffers in system RAM rather than burning limited
        // discrete-GPU PCIe BAR (DEVICE_LOCAL | HOST_VISIBLE) space.
        self.create_host_buffer_with_pref(size, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, 0, true)
    }

    unsafe fn create_readback_buffer(&mut self, size: usize) -> Option<VkBufferAlloc> {
        self.create_host_buffer_with_pref(
            size,
            VK_BUFFER_USAGE_TRANSFER_DST_BIT,
            VK_MEMORY_PROPERTY_HOST_CACHED_BIT,
            false,
        )
    }

    unsafe fn destroy_buffer_handle(&mut self, buffer: VkBuffer, mem: HostMemHandle) {
        if buffer != 0 {
            (self.dev_fns.destroy_buffer)(self.device, buffer, ptr::null());
        }
        if let Some((slab_id, offset, size)) = mem.slab {
            self.host_slabs
                .free(self.device, &self.dev_fns, slab_id, offset, size);
        } else if mem.memory != 0 {
            (self.dev_fns.free_memory)(self.device, mem.memory, ptr::null());
        }
    }

    unsafe fn destroy_buffer_alloc(&mut self, buf: &mut VkBufferAlloc) {
        if buf.mem.slab.is_none() && buf.mem.memory != 0 && !buf.mapped.is_null() {
            (self.dev_fns.unmap_memory)(self.device, buf.mem.memory);
        }
        buf.mapped = ptr::null_mut();
        let b = std::mem::replace(&mut buf.buffer, 0);
        let m = std::mem::take(&mut buf.mem);
        buf.capacity = 0;
        self.destroy_buffer_handle(b, m);
    }

    unsafe fn create_image_alloc(
        &self,
        width: u32,
        height: u32,
        mip_levels: u32,
        samples: u32,
        format: u32,
        usage: VkFlags,
        aspect: VkFlags,
    ) -> Option<VkImageAlloc> {
        let ici = VkImageCreateInfo {
            sType: VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            imageType: VK_IMAGE_TYPE_2D,
            format,
            extent: VkExtent3D {
                width: width.max(1),
                height: height.max(1),
                depth: 1,
            },
            mipLevels: mip_levels.max(1),
            arrayLayers: 1,
            samples: samples.max(1),
            tiling: VK_IMAGE_TILING_OPTIMAL,
            usage,
            sharingMode: VK_SHARING_MODE_EXCLUSIVE,
            queueFamilyIndexCount: 0,
            pQueueFamilyIndices: ptr::null(),
            initialLayout: VK_IMAGE_LAYOUT_UNDEFINED,
        };
        let mut image: VkImage = 0;
        if (self.dev_fns.create_image)(self.device, &ici, ptr::null(), &mut image) != VK_SUCCESS {
            return None;
        }
        let mut req = std::mem::zeroed::<VkMemoryRequirements>();
        (self.dev_fns.get_image_memory_requirements)(self.device, image, &mut req);
        let Some(mem_idx) = self.find_memory_type(
            req.memoryTypeBits,
            VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
            0,
        ) else {
            (self.dev_fns.destroy_image)(self.device, image, ptr::null());
            return None;
        };
        let mai = VkMemoryAllocateInfo {
            sType: VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            pNext: ptr::null(),
            allocationSize: req.size,
            memoryTypeIndex: mem_idx,
        };
        let mut memory: VkDeviceMemory = 0;
        if (self.dev_fns.allocate_memory)(self.device, &mai, ptr::null(), &mut memory) != VK_SUCCESS {
            (self.dev_fns.destroy_image)(self.device, image, ptr::null());
            return None;
        }
        if (self.dev_fns.bind_image_memory)(self.device, image, memory, 0) != VK_SUCCESS {
            (self.dev_fns.free_memory)(self.device, memory, ptr::null());
            (self.dev_fns.destroy_image)(self.device, image, ptr::null());
            return None;
        }
        let ivci = VkImageViewCreateInfo {
            sType: VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            image,
            viewType: VK_IMAGE_VIEW_TYPE_2D,
            format,
            components: VkComponentMapping {
                r: 0,
                g: 0,
                b: 0,
                a: 0,
            },
            subresourceRange: VkImageSubresourceRange {
                aspectMask: aspect,
                baseMipLevel: 0,
                levelCount: mip_levels.max(1),
                baseArrayLayer: 0,
                layerCount: 1,
            },
        };
        let mut view: VkImageView = 0;
        if (self.dev_fns.create_image_view)(self.device, &ivci, ptr::null(), &mut view) != VK_SUCCESS {
            (self.dev_fns.free_memory)(self.device, memory, ptr::null());
            (self.dev_fns.destroy_image)(self.device, image, ptr::null());
            return None;
        }
        Some(VkImageAlloc {
            image,
            memory,
            view,
            width: width.max(1),
            height: height.max(1),
            mip_levels: mip_levels.max(1),
            samples: samples.max(1),
            layout: VK_IMAGE_LAYOUT_UNDEFINED,
        })
    }

    unsafe fn destroy_image_alloc(&self, img: &mut VkImageAlloc) {
        if img.view != 0 {
            (self.dev_fns.destroy_image_view)(self.device, img.view, ptr::null());
            img.view = 0;
        }
        if img.image != 0 {
            (self.dev_fns.destroy_image)(self.device, img.image, ptr::null());
            img.image = 0;
        }
        if img.memory != 0 {
            (self.dev_fns.free_memory)(self.device, img.memory, ptr::null());
            img.memory = 0;
        }
    }

    unsafe fn cmd_transition_image(
        &self,
        cmd: VkCommandBuffer,
        image: VkImage,
        aspect: VkFlags,
        mip_levels: u32,
        old_layout: u32,
        new_layout: u32,
    ) {
        if old_layout == new_layout || image == 0 {
            return;
        }
        let (src_stage, src_access) = layout_stage_and_access(old_layout);
        let (dst_stage, dst_access) = layout_stage_and_access(new_layout);
        let barrier = VkImageMemoryBarrier {
            sType: VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            pNext: ptr::null(),
            srcAccessMask: src_access,
            dstAccessMask: dst_access,
            oldLayout: old_layout,
            newLayout: new_layout,
            srcQueueFamilyIndex: VK_QUEUE_FAMILY_IGNORED,
            dstQueueFamilyIndex: VK_QUEUE_FAMILY_IGNORED,
            image,
            subresourceRange: VkImageSubresourceRange {
                aspectMask: aspect,
                baseMipLevel: 0,
                levelCount: mip_levels.max(1),
                baseArrayLayer: 0,
                layerCount: 1,
            },
        };
        (self.dev_fns.cmd_pipeline_barrier)(
            cmd,
            src_stage,
            dst_stage,
            0,
            0,
            ptr::null(),
            0,
            ptr::null(),
            1,
            &barrier,
        );
    }

    unsafe fn transition_alloc(
        &self,
        cmd: VkCommandBuffer,
        img: &mut VkImageAlloc,
        aspect: VkFlags,
        new_layout: u32,
    ) {
        if img.layout != new_layout {
            self.cmd_transition_image(cmd, img.image, aspect, img.mip_levels, img.layout, new_layout);
            img.layout = new_layout;
        }
    }

    unsafe fn render_pass_for(&mut self, key: RenderPassKey) -> Option<VkRenderPass> {
        if let Some(&rp) = self.render_passes.get(&key) {
            return Some(rp);
        }
        let mut attachments = Vec::with_capacity(2);
        attachments.push(VkAttachmentDescription {
            flags: 0,
            format: self.color_format,
            samples: key.samples.max(1) as VkFlags,
            loadOp: VK_ATTACHMENT_LOAD_OP_LOAD,
            storeOp: VK_ATTACHMENT_STORE_OP_STORE,
            stencilLoadOp: VK_ATTACHMENT_LOAD_OP_DONT_CARE,
            stencilStoreOp: VK_ATTACHMENT_STORE_OP_DONT_CARE,
            initialLayout: VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            finalLayout: VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        });
        let color_ref = VkAttachmentReference {
            attachment: 0,
            layout: VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        };
        let ds_ref = VkAttachmentReference {
            attachment: 1,
            layout: VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
        };
        if key.has_stencil {
            attachments.push(VkAttachmentDescription {
                flags: 0,
                format: self.stencil_format,
                samples: key.samples.max(1) as VkFlags,
                loadOp: VK_ATTACHMENT_LOAD_OP_DONT_CARE,
                storeOp: VK_ATTACHMENT_STORE_OP_DONT_CARE,
                stencilLoadOp: VK_ATTACHMENT_LOAD_OP_LOAD,
                stencilStoreOp: VK_ATTACHMENT_STORE_OP_STORE,
                initialLayout: VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                finalLayout: VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
            });
        }
        let subpass = VkSubpassDescription {
            flags: 0,
            pipelineBindPoint: VK_PIPELINE_BIND_POINT_GRAPHICS,
            inputAttachmentCount: 0,
            pInputAttachments: ptr::null(),
            colorAttachmentCount: 1,
            pColorAttachments: &color_ref,
            pResolveAttachments: ptr::null(),
            pDepthStencilAttachment: if key.has_stencil { &ds_ref } else { ptr::null() },
            preserveAttachmentCount: 0,
            pPreserveAttachments: ptr::null(),
        };
        let dep = VkSubpassDependency {
            srcSubpass: VK_SUBPASS_EXTERNAL,
            dstSubpass: 0,
            srcStageMask: VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
            dstStageMask: VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
            srcAccessMask: VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
            dstAccessMask: VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
            dependencyFlags: 0,
        };
        let rp_ci = VkRenderPassCreateInfo {
            sType: VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            attachmentCount: attachments.len() as u32,
            pAttachments: attachments.as_ptr(),
            subpassCount: 1,
            pSubpasses: &subpass,
            dependencyCount: 1,
            pDependencies: &dep,
        };
        let mut rp: VkRenderPass = 0;
        if (self.dev_fns.create_render_pass)(self.device, &rp_ci, ptr::null(), &mut rp) != VK_SUCCESS
            || rp == 0
        {
            return None;
        }
        self.render_passes.insert(key, rp);
        Some(rp)
    }

    unsafe fn create_fb(
        &mut self,
        color_view: VkImageView,
        ds_view: Option<VkImageView>,
        samples: u8,
        width: u32,
        height: u32,
    ) -> Option<VkFramebuffer> {
        let rp = self.render_pass_for(RenderPassKey {
            samples,
            has_stencil: ds_view.is_some(),
        })?;
        let mut views = [color_view, 0];
        let count = if let Some(dv) = ds_view {
            views[1] = dv;
            2
        } else {
            1
        };
        let fb_ci = VkFramebufferCreateInfo {
            sType: VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            renderPass: rp,
            attachmentCount: count,
            pAttachments: views.as_ptr(),
            width: width.max(1),
            height: height.max(1),
            layers: 1,
        };
        let mut fb: VkFramebuffer = 0;
        if (self.dev_fns.create_framebuffer)(self.device, &fb_ci, ptr::null(), &mut fb) != VK_SUCCESS
            || fb == 0
        {
            return None;
        }
        Some(fb)
    }

    unsafe fn pipeline_for(&mut self, key: PsoKey) -> Option<VkPipeline> {
        if let Some(&pipe) = self.pipelines.get(&key) {
            return Some(pipe);
        }
        let rp = self.render_pass_for(RenderPassKey {
            samples: key.samples,
            has_stencil: key.has_stencil,
        })?;

        let (vs_mod, vs_name, fs_mod, fs_name, topology) = match key.program {
            0 => (
                self.sm_mesh_vs,
                c"p2l_mesh_vs",
                self.sm_mesh_fs,
                c"p2l_mesh_fs",
                VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,
            ),
            1 => (
                self.sm_full_vs,
                c"p2l_fullscreen_vs",
                self.sm_comp_fs,
                c"p2l_composite_fs",
                VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,
            ),
            2 => (
                self.sm_line_vs,
                c"p2l_line_vs",
                self.sm_line_fs,
                c"p2l_line_fs",
                VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP,
            ),
            3 => (
                self.sm_point_vs,
                c"p2l_point_vs",
                self.sm_point_fs,
                c"p2l_point_fs",
                VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP,
            ),
            _ => (
                self.sm_full_vs,
                c"p2l_fullscreen_vs",
                self.sm_down_fs,
                c"p2l_downsample_fs",
                VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,
            ),
        };

        let stages = [
            VkPipelineShaderStageCreateInfo {
                sType: VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                pNext: ptr::null(),
                flags: 0,
                stage: VK_SHADER_STAGE_VERTEX_BIT,
                module: vs_mod,
                pName: vs_name.as_ptr(),
                pSpecializationInfo: ptr::null(),
            },
            VkPipelineShaderStageCreateInfo {
                sType: VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                pNext: ptr::null(),
                flags: 0,
                stage: VK_SHADER_STAGE_FRAGMENT_BIT,
                module: fs_mod,
                pName: fs_name.as_ptr(),
                pSpecializationInfo: ptr::null(),
            },
        ];

        let mesh_bindings = [
            VkVertexInputBindingDescription {
                binding: 0,
                stride: 8,
                inputRate: VK_VERTEX_INPUT_RATE_VERTEX,
            },
            VkVertexInputBindingDescription {
                binding: 1,
                stride: 8,
                inputRate: VK_VERTEX_INPUT_RATE_VERTEX,
            },
        ];
        let mesh_attrs = [
            VkVertexInputAttributeDescription {
                location: 0,
                binding: 0,
                format: VK_FORMAT_R32G32_SFLOAT,
                offset: 0,
            },
            VkVertexInputAttributeDescription {
                location: 1,
                binding: 1,
                format: VK_FORMAT_R32G32_SFLOAT,
                offset: 0,
            },
        ];
        let line_bindings = [VkVertexInputBindingDescription {
            binding: 0,
            stride: 16,
            inputRate: VK_VERTEX_INPUT_RATE_INSTANCE,
        }];
        let line_attrs = [VkVertexInputAttributeDescription {
            location: 0,
            binding: 0,
            format: VK_FORMAT_R32G32B32A32_SFLOAT,
            offset: 0,
        }];
        let point_bindings = [VkVertexInputBindingDescription {
            binding: 0,
            stride: 8,
            inputRate: VK_VERTEX_INPUT_RATE_INSTANCE,
        }];
        let point_attrs = [VkVertexInputAttributeDescription {
            location: 0,
            binding: 0,
            format: VK_FORMAT_R32G32_SFLOAT,
            offset: 0,
        }];

        let vertex_input = match key.program {
            0 => VkPipelineVertexInputStateCreateInfo {
                sType: VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
                pNext: ptr::null(),
                flags: 0,
                vertexBindingDescriptionCount: mesh_bindings.len() as u32,
                pVertexBindingDescriptions: mesh_bindings.as_ptr(),
                vertexAttributeDescriptionCount: mesh_attrs.len() as u32,
                pVertexAttributeDescriptions: mesh_attrs.as_ptr(),
            },
            2 => VkPipelineVertexInputStateCreateInfo {
                sType: VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
                pNext: ptr::null(),
                flags: 0,
                vertexBindingDescriptionCount: line_bindings.len() as u32,
                pVertexBindingDescriptions: line_bindings.as_ptr(),
                vertexAttributeDescriptionCount: line_attrs.len() as u32,
                pVertexAttributeDescriptions: line_attrs.as_ptr(),
            },
            3 => VkPipelineVertexInputStateCreateInfo {
                sType: VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
                pNext: ptr::null(),
                flags: 0,
                vertexBindingDescriptionCount: point_bindings.len() as u32,
                pVertexBindingDescriptions: point_bindings.as_ptr(),
                vertexAttributeDescriptionCount: point_attrs.len() as u32,
                pVertexAttributeDescriptions: point_attrs.as_ptr(),
            },
            _ => VkPipelineVertexInputStateCreateInfo {
                sType: VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
                pNext: ptr::null(),
                flags: 0,
                vertexBindingDescriptionCount: 0,
                pVertexBindingDescriptions: ptr::null(),
                vertexAttributeDescriptionCount: 0,
                pVertexAttributeDescriptions: ptr::null(),
            },
        };

        let input_asm = VkPipelineInputAssemblyStateCreateInfo {
            sType: VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            topology,
            primitiveRestartEnable: VK_FALSE,
        };

        let viewport_state = VkPipelineViewportStateCreateInfo {
            sType: VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            viewportCount: 1,
            pViewports: ptr::null(),
            scissorCount: 1,
            pScissors: ptr::null(),
        };

        let raster = VkPipelineRasterizationStateCreateInfo {
            sType: VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            depthClampEnable: VK_FALSE,
            rasterizerDiscardEnable: VK_FALSE,
            polygonMode: VK_POLYGON_MODE_FILL,
            cullMode: match key.cull {
                1 => VK_CULL_MODE_BACK_BIT,
                2 => VK_CULL_MODE_FRONT_BIT,
                _ => VK_CULL_MODE_NONE,
            },
            frontFace: VK_FRONT_FACE_COUNTER_CLOCKWISE,
            depthBiasEnable: VK_FALSE,
            depthBiasConstantFactor: 0.0,
            depthBiasClamp: 0.0,
            depthBiasSlopeFactor: 0.0,
            lineWidth: 1.0,
        };

        let msaa = VkPipelineMultisampleStateCreateInfo {
            sType: VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            rasterizationSamples: key.samples.max(1) as VkFlags,
            sampleShadingEnable: VK_FALSE,
            minSampleShading: 1.0,
            pSampleMask: ptr::null(),
            alphaToCoverageEnable: VK_FALSE,
            alphaToOneEnable: VK_FALSE,
        };

        let (stencil_enable, st_state) = if !key.has_stencil || key.stencil == 0 {
            (
                VK_FALSE,
                VkStencilOpState {
                    failOp: VK_STENCIL_OP_KEEP,
                    passOp: VK_STENCIL_OP_KEEP,
                    depthFailOp: VK_STENCIL_OP_KEEP,
                    compareOp: VK_COMPARE_OP_ALWAYS,
                    compareMask: 0xff,
                    writeMask: 0xff,
                    reference: 0,
                },
            )
        } else {
            let st = match key.stencil {
                1 => VkStencilOpState {
                    failOp: VK_STENCIL_OP_KEEP,
                    passOp: VK_STENCIL_OP_REPLACE,
                    depthFailOp: VK_STENCIL_OP_KEEP,
                    compareOp: VK_COMPARE_OP_ALWAYS,
                    compareMask: 0xff,
                    writeMask: 0xff,
                    reference: 1,
                },
                2 => VkStencilOpState {
                    failOp: VK_STENCIL_OP_KEEP,
                    passOp: VK_STENCIL_OP_KEEP,
                    depthFailOp: VK_STENCIL_OP_KEEP,
                    compareOp: VK_COMPARE_OP_EQUAL,
                    compareMask: 0xff,
                    writeMask: 0x00,
                    reference: 1,
                },
                3 => VkStencilOpState {
                    failOp: VK_STENCIL_OP_KEEP,
                    passOp: VK_STENCIL_OP_INVERT,
                    depthFailOp: VK_STENCIL_OP_KEEP,
                    compareOp: VK_COMPARE_OP_ALWAYS,
                    compareMask: 0xff,
                    writeMask: 0xff,
                    reference: 0,
                },
                4 => VkStencilOpState {
                    failOp: VK_STENCIL_OP_ZERO,
                    passOp: VK_STENCIL_OP_ZERO,
                    depthFailOp: VK_STENCIL_OP_ZERO,
                    compareOp: VK_COMPARE_OP_NOT_EQUAL,
                    compareMask: 0xff,
                    writeMask: 0xff,
                    reference: 0,
                },
                _ => VkStencilOpState {
                    failOp: VK_STENCIL_OP_KEEP,
                    passOp: VK_STENCIL_OP_INCREMENT_AND_CLAMP,
                    depthFailOp: VK_STENCIL_OP_KEEP,
                    compareOp: VK_COMPARE_OP_EQUAL,
                    compareMask: 0xff,
                    writeMask: 0xff,
                    reference: 0,
                },
            };
            (VK_TRUE, st)
        };

        let ds_state = VkPipelineDepthStencilStateCreateInfo {
            sType: VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            depthTestEnable: VK_FALSE,
            depthWriteEnable: VK_FALSE,
            depthCompareOp: VK_COMPARE_OP_ALWAYS,
            depthBoundsTestEnable: VK_FALSE,
            stencilTestEnable: stencil_enable,
            front: st_state,
            back: st_state,
            minDepthBounds: 0.0,
            maxDepthBounds: 1.0,
        };

        let write_mask = if key.color_write { 0xf } else { 0 };
        let blend_att = match key.blend {
            0 => VkPipelineColorBlendAttachmentState {
                blendEnable: VK_FALSE,
                srcColorBlendFactor: VK_BLEND_FACTOR_ONE,
                dstColorBlendFactor: VK_BLEND_FACTOR_ZERO,
                colorBlendOp: VK_BLEND_OP_ADD,
                srcAlphaBlendFactor: VK_BLEND_FACTOR_ONE,
                dstAlphaBlendFactor: VK_BLEND_FACTOR_ZERO,
                alphaBlendOp: VK_BLEND_OP_ADD,
                colorWriteMask: write_mask,
            },
            1 => VkPipelineColorBlendAttachmentState {
                blendEnable: VK_TRUE,
                srcColorBlendFactor: VK_BLEND_FACTOR_ONE,
                dstColorBlendFactor: VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                colorBlendOp: VK_BLEND_OP_ADD,
                srcAlphaBlendFactor: VK_BLEND_FACTOR_ONE,
                dstAlphaBlendFactor: VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                alphaBlendOp: VK_BLEND_OP_ADD,
                colorWriteMask: write_mask,
            },
            2 => VkPipelineColorBlendAttachmentState {
                blendEnable: VK_TRUE,
                srcColorBlendFactor: VK_BLEND_FACTOR_ONE,
                dstColorBlendFactor: VK_BLEND_FACTOR_ONE,
                colorBlendOp: VK_BLEND_OP_ADD,
                srcAlphaBlendFactor: VK_BLEND_FACTOR_ZERO,
                dstAlphaBlendFactor: VK_BLEND_FACTOR_ONE,
                alphaBlendOp: VK_BLEND_OP_ADD,
                colorWriteMask: write_mask,
            },
            _ => VkPipelineColorBlendAttachmentState {
                blendEnable: VK_TRUE,
                srcColorBlendFactor: VK_BLEND_FACTOR_DST_COLOR,
                dstColorBlendFactor: VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                colorBlendOp: VK_BLEND_OP_ADD,
                srcAlphaBlendFactor: VK_BLEND_FACTOR_ZERO,
                dstAlphaBlendFactor: VK_BLEND_FACTOR_ONE,
                alphaBlendOp: VK_BLEND_OP_ADD,
                colorWriteMask: write_mask,
            },
        };
        let blend_state = VkPipelineColorBlendStateCreateInfo {
            sType: VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            logicOpEnable: VK_FALSE,
            logicOp: 0,
            attachmentCount: 1,
            pAttachments: &blend_att,
            blendConstants: [0.0; 4],
        };

        let dyn_states = [VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR];
        let dyn_state = VkPipelineDynamicStateCreateInfo {
            sType: VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            dynamicStateCount: dyn_states.len() as u32,
            pDynamicStates: dyn_states.as_ptr(),
        };

        let gp_ci = VkGraphicsPipelineCreateInfo {
            sType: VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
            stageCount: stages.len() as u32,
            pStages: stages.as_ptr(),
            pVertexInputState: &vertex_input,
            pInputAssemblyState: &input_asm,
            pTessellationState: ptr::null(),
            pViewportState: &viewport_state,
            pRasterizationState: &raster,
            pMultisampleState: &msaa,
            pDepthStencilState: &ds_state,
            pColorBlendState: &blend_state,
            pDynamicState: &dyn_state,
            layout: self.pipeline_layout,
            renderPass: rp,
            subpass: 0,
            basePipelineHandle: 0,
            basePipelineIndex: -1,
        };

        let mut pipe: VkPipeline = 0;
        let r = (self.dev_fns.create_graphics_pipelines)(
            self.device,
            0,
            1,
            &gp_ci,
            ptr::null(),
            &mut pipe,
        );
        if r != VK_SUCCESS || pipe == 0 {
            return None;
        }
        self.pipelines.insert(key, pipe);
        Some(pipe)
    }

    unsafe fn supports_msaa(&self, samples: u32) -> bool {
        let mut mask =
            self.limits.framebufferColorSampleCounts & self.limits.framebufferStencilSampleCounts;
        if (self.stencil_aspect & VK_IMAGE_ASPECT_DEPTH_BIT) != 0 {
            mask &= self.limits.framebufferDepthSampleCounts;
        }
        if (mask & samples) == 0 {
            return false;
        }
        if let Some(f) = self.inst_fns.get_physical_device_image_format_properties {
            let mut c_ifp = std::mem::zeroed::<VkImageFormatProperties>();
            let r1 = f(
                self.physical_device,
                self.color_format,
                VK_IMAGE_TYPE_2D,
                VK_IMAGE_TILING_OPTIMAL,
                VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                0,
                &mut c_ifp,
            );
            let mut d_ifp = std::mem::zeroed::<VkImageFormatProperties>();
            let r2 = f(
                self.physical_device,
                self.stencil_format,
                VK_IMAGE_TYPE_2D,
                VK_IMAGE_TILING_OPTIMAL,
                VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
                0,
                &mut d_ifp,
            );
            if r1 != VK_SUCCESS || r2 != VK_SUCCESS {
                return false;
            }
            return (c_ifp.sampleCounts & samples) != 0 && (d_ifp.sampleCounts & samples) != 0;
        }
        true
    }

    #[inline]
    fn sampler_for(&self, tex: &VkTextureEntry, nearest_mag: bool) -> VkSampler {
        let idx = if nearest_mag || tex.filtering == FILTER_NEAREST {
            0
        } else if tex.img.mip_levels <= 1 || tex.filtering < FILTER_TRILINEAR {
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

    unsafe fn destroy_retired(&mut self, res: RetiredResource) {
        match res {
            RetiredResource::Buffer(b, m) => {
                self.destroy_buffer_handle(b, m);
            }
            RetiredResource::Image(i, m, v) => {
                if v != 0 {
                    (self.dev_fns.destroy_image_view)(self.device, v, ptr::null());
                }
                if i != 0 {
                    (self.dev_fns.destroy_image)(self.device, i, ptr::null());
                }
                if m != 0 {
                    (self.dev_fns.free_memory)(self.device, m, ptr::null());
                }
            }
            RetiredResource::Framebuffer(fb) => {
                if fb != 0 {
                    (self.dev_fns.destroy_framebuffer)(self.device, fb, ptr::null());
                }
            }
        }
    }

    fn recompute_completed_seq(&mut self) {
        let mut min_in_flight = u64::MAX;
        for up in &self.pending_uploads {
            min_in_flight = min_in_flight.min(up.seq);
        }
        for f in &self.frames {
            if f.submitted {
                min_in_flight = min_in_flight.min(f.submit_seq);
            }
        }
        let safe = if min_in_flight == u64::MAX {
            self.next_seq.saturating_sub(1)
        } else {
            min_in_flight.saturating_sub(1)
        };
        self.completed_seq = self.completed_seq.max(safe);
    }

    unsafe fn reclaim_completed(&mut self) {
        // Reclaim finished async uploads
        let mut remaining = VecDeque::with_capacity(self.pending_uploads.len());
        while let Some(up) = self.pending_uploads.pop_front() {
            let st = (self.dev_fns.get_fence_status)(self.device, up.fence);
            if self.check_vk(st) {
                (self.dev_fns.destroy_fence)(self.device, up.fence, ptr::null());
                (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &up.cmd_buf);
                self.destroy_buffer_handle(up.staging_buf, up.staging_mem);
            } else {
                remaining.push_back(up);
            }
        }
        self.pending_uploads = remaining;

        // Poll in-flight frame fences without blocking
        let mut completed_old_bufs: Vec<(VkBuffer, HostMemHandle)> = Vec::new();
        for idx in 0..self.frames.len() {
            if self.frames[idx].submitted {
                let fence = self.frames[idx].fence;
                let st = (self.dev_fns.get_fence_status)(self.device, fence);
                if self.check_vk(st) {
                    self.frames[idx].submitted = false;
                    completed_old_bufs.append(&mut self.frames[idx].old_buffers);
                }
            }
        }
        for (b, m) in completed_old_bufs {
            self.destroy_buffer_handle(b, m);
        }

        self.recompute_completed_seq();

        // Destroy resources whose last-use seq has completed across all in-flight submissions.
        while let Some(&(seq, _)) = self.retired.front() {
            if seq > self.completed_seq {
                break;
            }
            if let Some((_, res)) = self.retired.pop_front() {
                self.destroy_retired(res);
            }
        }
    }

    fn pending_retire_seq(&self) -> u64 {
        self.next_seq.saturating_sub(1)
    }

    fn retire_image_alloc(&mut self, img: VkImageAlloc, seq: u64) {
        if img.image != 0 || img.memory != 0 || img.view != 0 {
            self.retired
                .push_back((seq, RetiredResource::Image(img.image, img.memory, img.view)));
        }
    }

    fn retire_buffer_alloc(&mut self, mut buf: VkBufferAlloc, seq: u64) {
        if buf.mem.slab.is_none() && buf.mem.memory != 0 && !buf.mapped.is_null() {
            unsafe {
                (self.dev_fns.unmap_memory)(self.device, buf.mem.memory);
            }
        }
        buf.mapped = ptr::null_mut();
        if buf.buffer != 0 || buf.mem.is_valid() {
            self.retired
                .push_back((seq, RetiredResource::Buffer(buf.buffer, buf.mem)));
        }
    }

    fn retire_fb(&mut self, fb: VkFramebuffer, seq: u64) {
        if fb != 0 {
            self.retired.push_back((seq, RetiredResource::Framebuffer(fb)));
        }
    }

    fn retire_offscreen(&mut self, off: VkOffscreen, seq: u64) {
        self.retire_fb(off.fb, seq);
        self.retire_image_alloc(off.color, seq);
        if let Some(st) = off.stencil {
            self.retire_image_alloc(st, seq);
        }
    }

    unsafe fn wait_all_in_flight(&mut self) {
        let mut uploads = std::mem::take(&mut self.pending_uploads);
        for up in uploads.drain(..) {
            let wr = (self.dev_fns.wait_for_fences)(self.device, 1, &up.fence, VK_TRUE, u64::MAX);
            let _ = self.check_vk(wr);
            (self.dev_fns.destroy_fence)(self.device, up.fence, ptr::null());
            (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &up.cmd_buf);
            self.destroy_buffer_handle(up.staging_buf, up.staging_mem);
        }
        let mut old_bufs: Vec<(VkBuffer, HostMemHandle)> = Vec::new();
        for idx in 0..self.frames.len() {
            if self.frames[idx].submitted {
                let fence = self.frames[idx].fence;
                let wr = (self.dev_fns.wait_for_fences)(self.device, 1, &fence, VK_TRUE, u64::MAX);
                let _ = self.check_vk(wr);
                self.frames[idx].submitted = false;
            }
            old_bufs.append(&mut self.frames[idx].old_buffers);
        }
        for (b, m) in old_bufs {
            self.destroy_buffer_handle(b, m);
        }
        self.recompute_completed_seq();
        while let Some((_, res)) = self.retired.pop_front() {
            self.destroy_retired(res);
        }
    }

    unsafe fn alloc_upload_cmd_and_fence(&self) -> Option<(VkCommandBuffer, VkFence)> {
        let ai = VkCommandBufferAllocateInfo {
            sType: VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
            pNext: ptr::null(),
            commandPool: self.upload_pool,
            level: VK_COMMAND_BUFFER_LEVEL_PRIMARY,
            commandBufferCount: 1,
        };
        let mut cmd: VkCommandBuffer = ptr::null_mut();
        if (self.dev_fns.allocate_command_buffers)(self.device, &ai, &mut cmd) != VK_SUCCESS {
            return None;
        }
        let fci = VkFenceCreateInfo {
            sType: VK_STRUCTURE_TYPE_FENCE_CREATE_INFO,
            pNext: ptr::null(),
            flags: 0,
        };
        let mut fence: VkFence = 0;
        if (self.dev_fns.create_fence)(self.device, &fci, ptr::null(), &mut fence) != VK_SUCCESS {
            (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &cmd);
            return None;
        }
        let bi = VkCommandBufferBeginInfo {
            sType: VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            pNext: ptr::null(),
            flags: VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
            pInheritanceInfo: ptr::null(),
        };
        if (self.dev_fns.begin_command_buffer)(cmd, &bi) != VK_SUCCESS {
            (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
            (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &cmd);
            return None;
        }
        Some((cmd, fence))
    }

    unsafe fn upload_image_mips_async(
        &mut self,
        img: &mut VkImageAlloc,
        mips: &[MipLevel<'_>],
        wait_sync: bool,
    ) -> bool {
        if self.device_lost {
            return false;
        }
        let copy_align = (self.limits.optimalBufferCopyOffsetAlignment as usize).max(16);
        let mut total_bytes = 0usize;
        let mut offsets = Vec::with_capacity(mips.len());
        for m in mips {
            let Some(aligned) = total_bytes
                .checked_add(copy_align - 1)
                .map(|v| (v / copy_align) * copy_align)
            else {
                return false;
            };
            let Some(mip_bytes) = (m.width as usize)
                .checked_mul(m.height as usize)
                .and_then(|px| px.checked_mul(4))
            else {
                return false;
            };
            let Some(next_total) = aligned.checked_add(mip_bytes) else {
                return false;
            };
            offsets.push(aligned);
            total_bytes = next_total;
        }
        let Some(mut staging) = self.create_staging_buffer(total_bytes.max(16)) else {
            return false;
        };

        let need_swap = self.color_format == VK_FORMAT_R8G8B8A8_UNORM;
        for (m, &off) in mips.iter().zip(offsets.iter()) {
            let byte_len = (m.width as usize) * (m.height as usize) * 4;
            let dst = std::slice::from_raw_parts_mut(staging.mapped.add(off), byte_len);
            if m.bgra_premul.len() >= byte_len {
                if need_swap {
                    rgba_from_bgra_copy(&m.bgra_premul[..byte_len], dst);
                } else {
                    dst.copy_from_slice(&m.bgra_premul[..byte_len]);
                }
            } else {
                dst.fill(0);
            }
        }
        // Unmap dedicated staging buffer before retiring/transferring (slab buffers remain persistently mapped).
        if staging.mem.slab.is_none() && staging.mem.memory != 0 && !staging.mapped.is_null() {
            (self.dev_fns.unmap_memory)(self.device, staging.mem.memory);
        }
        staging.mapped = ptr::null_mut();

        let Some((cmd, fence)) = self.alloc_upload_cmd_and_fence() else {
            self.destroy_buffer_alloc(&mut staging);
            return false;
        };

        self.cmd_transition_image(
            cmd,
            img.image,
            VK_IMAGE_ASPECT_COLOR_BIT,
            img.mip_levels,
            img.layout,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        );

        let mut regions = Vec::with_capacity(mips.len());
        for (lvl, (m, &off)) in mips.iter().zip(offsets.iter()).enumerate() {
            regions.push(VkBufferImageCopy {
                bufferOffset: off as VkDeviceSize,
                bufferRowLength: 0,
                bufferImageHeight: 0,
                imageSubresource: VkImageSubresourceLayers {
                    aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                    mipLevel: lvl as u32,
                    baseArrayLayer: 0,
                    layerCount: 1,
                },
                imageOffset: VkOffset3D { x: 0, y: 0, z: 0 },
                imageExtent: VkExtent3D {
                    width: m.width,
                    height: m.height,
                    depth: 1,
                },
            });
        }
        (self.dev_fns.cmd_copy_buffer_to_image)(
            cmd,
            staging.buffer,
            img.image,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            regions.len() as u32,
            regions.as_ptr(),
        );
        self.cmd_transition_image(
            cmd,
            img.image,
            VK_IMAGE_ASPECT_COLOR_BIT,
            img.mip_levels,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        );

        let er = (self.dev_fns.end_command_buffer)(cmd);
        if !self.check_vk(er) {
            (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
            (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &cmd);
            self.destroy_buffer_alloc(&mut staging);
            return false;
        }
        let si = VkSubmitInfo {
            sType: VK_STRUCTURE_TYPE_SUBMIT_INFO,
            pNext: ptr::null(),
            waitSemaphoreCount: 0,
            pWaitSemaphores: ptr::null(),
            pWaitDstStageMask: ptr::null(),
            commandBufferCount: 1,
            pCommandBuffers: &cmd,
            signalSemaphoreCount: 0,
            pSignalSemaphores: ptr::null(),
        };
        let sr = (self.dev_fns.queue_submit)(self.queue, 1, &si, fence);
        if !self.check_vk(sr) {
            (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
            (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &cmd);
            self.destroy_buffer_alloc(&mut staging);
            return false;
        }

        // Commit layout only after submit succeeded.
        img.layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

        let seq = self.next_seq;
        self.next_seq += 1;

        if wait_sync {
            let wr = (self.dev_fns.wait_for_fences)(self.device, 1, &fence, VK_TRUE, u64::MAX);
            if !self.check_vk(wr) {
                self.pending_uploads.push_back(PendingUpload {
                    fence,
                    cmd_buf: cmd,
                    staging_buf: staging.buffer,
                    staging_mem: staging.mem,
                    seq,
                });
                return false;
            }
            (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
            (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &cmd);
            self.destroy_buffer_alloc(&mut staging);
            self.recompute_completed_seq();
        } else {
            self.pending_uploads.push_back(PendingUpload {
                fence,
                cmd_buf: cmd,
                staging_buf: staging.buffer,
                staging_mem: staging.mem,
                seq,
            });
        }
        true
    }

    unsafe fn upload_image_mips_sync(&mut self, img: &mut VkImageAlloc, mips: &[MipLevel<'_>]) -> bool {
        self.upload_image_mips_async(img, mips, true)
    }

    unsafe fn make_offscreen(
        &mut self,
        w: u32,
        h: u32,
        with_stencil: bool,
    ) -> Option<VkOffscreen> {
        let color = self.create_image_alloc(
            w,
            h,
            1,
            1,
            self.color_format,
            VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                | VK_IMAGE_USAGE_SAMPLED_BIT
                | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
            VK_IMAGE_ASPECT_COLOR_BIT,
        )?;
        let stencil = if with_stencil {
            let Some(st) = self.create_image_alloc(
                w,
                h,
                1,
                1,
                self.stencil_format,
                VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
                self.stencil_aspect,
            ) else {
                let mut c = color;
                self.destroy_image_alloc(&mut c);
                return None;
            };
            Some(st)
        } else {
            None
        };
        let Some(fb) = self.create_fb(color.view, stencil.as_ref().map(|s| s.view), 1, w, h) else {
            let mut c = color;
            self.destroy_image_alloc(&mut c);
            if let Some(mut s) = stencil {
                self.destroy_image_alloc(&mut s);
            }
            return None;
        };
        Some(VkOffscreen {
            color,
            stencil,
            fb,
            width: w,
            height: h,
        })
    }

    unsafe fn ensure_snapshot(&mut self, w: u32, h: u32) -> Option<VkImageView> {
        if let Some(ref img) = self.snapshot_img {
            if img.width >= w && img.height >= h {
                return Some(img.view);
            }
        }
        let nw = self.snapshot_img.as_ref().map_or(w, |s| s.width.max(w)).max(64);
        let nh = self.snapshot_img.as_ref().map_or(h, |s| s.height.max(h)).max(64);
        let img = self.create_image_alloc(
            nw,
            nh,
            1,
            1,
            self.color_format,
            VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
            VK_IMAGE_ASPECT_COLOR_BIT,
        )?;
        let view = img.view;
        if let Some(old) = self.snapshot_img.replace(img) {
            let seq = self.pending_retire_seq();
            self.retire_image_alloc(old, seq);
        }
        Some(view)
    }

    unsafe fn release_target_resources(&mut self, target: &mut VulkanTarget) {
        let seq = self.pending_retire_seq();
        self.retire_fb(target.resolve_fb, seq);
        self.retire_fb(target.resolve_no_ds_fb, seq);
        self.retire_fb(target.msaa_fb, seq);
        self.retire_fb(target.ssaa_fb, seq);
        target.resolve_fb = 0;
        target.resolve_no_ds_fb = 0;
        target.msaa_fb = 0;
        target.ssaa_fb = 0;

        let old_resolve = std::mem::take(&mut target.resolve_img);
        self.retire_image_alloc(old_resolve, seq);
        if let Some(old_msaa) = target.msaa_img.take() {
            self.retire_image_alloc(old_msaa, seq);
        }
        if let Some(old_ssaa) = target.ssaa_img.take() {
            self.retire_image_alloc(old_ssaa, seq);
        }
        if let Some(old_ds) = target.ds_img.take() {
            self.retire_image_alloc(old_ds, seq);
        }
        target.external_layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    }

    // --- Per-frame staging helpers ---

    unsafe fn stage_uniform(&mut self, slot_idx: usize, uni: &ShaderUniforms) -> Option<(VkBuffer, u32)> {
        let size = std::mem::size_of::<ShaderUniforms>();
        let aligned_off = align_up(self.frames[slot_idx].ubo_cursor, self.ubo_align);
        if aligned_off + size > self.frames[slot_idx].ubo_buf.capacity {
            let new_cap = (self.frames[slot_idx].ubo_buf.capacity * 2).max(aligned_off + size + 4096);
            let new_buf = self.create_host_buffer(new_cap, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT)?;
            let old = std::mem::replace(&mut self.frames[slot_idx].ubo_buf, new_buf);
            if old.mem.slab.is_none() && old.mem.memory != 0 && !old.mapped.is_null() {
                (self.dev_fns.unmap_memory)(self.device, old.mem.memory);
            }
            self.frames[slot_idx].old_buffers.push((old.buffer, old.mem));
            self.frames[slot_idx].ubo_cursor = 0;
        }
        let off = align_up(self.frames[slot_idx].ubo_cursor, self.ubo_align);
        let dst = self.frames[slot_idx].ubo_buf.mapped.add(off) as *mut ShaderUniforms;
        ptr::write(dst, *uni);
        self.frames[slot_idx].ubo_cursor = off + size;
        Some((self.frames[slot_idx].ubo_buf.buffer, off as u32))
    }

    unsafe fn stage_transient_bytes(
        &mut self,
        slot_idx: usize,
        bytes: &[u8],
        align: usize,
    ) -> Option<(VkBuffer, VkDeviceSize)> {
        if bytes.is_empty() {
            return None;
        }
        let aligned_off = align_up(self.frames[slot_idx].vtx_cursor, align);
        if aligned_off + bytes.len() > self.frames[slot_idx].vtx_buf.capacity {
            let new_cap = (self.frames[slot_idx].vtx_buf.capacity * 2)
                .max(bytes.len() + 64 * 1024);
            let new_buf = self.create_host_buffer(
                new_cap,
                VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_INDEX_BUFFER_BIT,
            )?;
            let old = std::mem::replace(&mut self.frames[slot_idx].vtx_buf, new_buf);
            if old.mem.slab.is_none() && old.mem.memory != 0 && !old.mapped.is_null() {
                (self.dev_fns.unmap_memory)(self.device, old.mem.memory);
            }
            self.frames[slot_idx].old_buffers.push((old.buffer, old.mem));
            self.frames[slot_idx].vtx_cursor = 0;
        }
        let off = align_up(self.frames[slot_idx].vtx_cursor, align);
        ptr::copy_nonoverlapping(bytes.as_ptr(), self.frames[slot_idx].vtx_buf.mapped.add(off), bytes.len());
        self.frames[slot_idx].vtx_cursor = off + bytes.len();
        Some((self.frames[slot_idx].vtx_buf.buffer, off as VkDeviceSize))
    }

    unsafe fn get_or_alloc_desc_set(
        &mut self,
        slot_idx: usize,
        ubo_buf: VkBuffer,
        tex0: VkImageView,
        tex1: VkImageView,
        tex2: VkImageView,
        samp0: VkSampler,
    ) -> Option<VkDescriptorSet> {
        let key = DescKey {
            ubo_buf,
            tex0,
            tex1,
            tex2,
            samp0,
        };
        if let Some(&set) = self.frames[slot_idx].desc_cache.get(&key) {
            return Some(set);
        }

        let mut set: VkDescriptorSet = 0;
        let mut alloc_ok = false;
        loop {
            let pool_idx = self.frames[slot_idx].active_desc_pool;
            if pool_idx >= self.frames[slot_idx].desc_pools.len() {
                let Ok(new_pool) = self.create_descriptor_pool_chunk() else {
                    return None;
                };
                self.frames[slot_idx].desc_pools.push(new_pool);
            }
            let pool = self.frames[slot_idx].desc_pools[pool_idx];
            let ai = VkDescriptorSetAllocateInfo {
                sType: VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                pNext: ptr::null(),
                descriptorPool: pool,
                descriptorSetCount: 1,
                pSetLayouts: &self.desc_set_layout,
            };
            let r = (self.dev_fns.allocate_descriptor_sets)(self.device, &ai, &mut set);
            if r == VK_SUCCESS && set != 0 {
                alloc_ok = true;
                break;
            }
            if r != VK_ERROR_OUT_OF_POOL_MEMORY && r != VK_ERROR_FRAGMENTED_POOL {
                self.note_vk_result(r);
                return None;
            }
            // Pool exhausted/fragmented: advance to next chunk
            self.frames[slot_idx].active_desc_pool += 1;
            if self.frames[slot_idx].active_desc_pool > 64 {
                break;
            }
        }
        if !alloc_ok {
            return None;
        }

        let buf_info = VkDescriptorBufferInfo {
            buffer: ubo_buf,
            offset: 0,
            range: std::mem::size_of::<ShaderUniforms>() as VkDeviceSize,
        };
        let img0 = VkDescriptorImageInfo {
            sampler: 0,
            imageView: tex0,
            imageLayout: VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        };
        let img1 = VkDescriptorImageInfo {
            sampler: 0,
            imageView: tex1,
            imageLayout: VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        };
        let img2 = VkDescriptorImageInfo {
            sampler: 0,
            imageView: tex2,
            imageLayout: VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        };
        let s0 = VkDescriptorImageInfo {
            sampler: samp0,
            imageView: 0,
            imageLayout: VK_IMAGE_LAYOUT_UNDEFINED,
        };
        let s_lin = VkDescriptorImageInfo {
            sampler: self.samplers[1],
            imageView: 0,
            imageLayout: VK_IMAGE_LAYOUT_UNDEFINED,
        };

        let writes = [
            VkWriteDescriptorSet {
                sType: VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                pNext: ptr::null(),
                dstSet: set,
                dstBinding: 0,
                dstArrayElement: 0,
                descriptorCount: 1,
                descriptorType: VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC,
                pImageInfo: ptr::null(),
                pBufferInfo: &buf_info,
                pTexelBufferView: ptr::null(),
            },
            VkWriteDescriptorSet {
                sType: VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                pNext: ptr::null(),
                dstSet: set,
                dstBinding: 1,
                dstArrayElement: 0,
                descriptorCount: 1,
                descriptorType: VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
                pImageInfo: &img0,
                pBufferInfo: ptr::null(),
                pTexelBufferView: ptr::null(),
            },
            VkWriteDescriptorSet {
                sType: VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                pNext: ptr::null(),
                dstSet: set,
                dstBinding: 2,
                dstArrayElement: 0,
                descriptorCount: 1,
                descriptorType: VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
                pImageInfo: &img1,
                pBufferInfo: ptr::null(),
                pTexelBufferView: ptr::null(),
            },
            VkWriteDescriptorSet {
                sType: VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                pNext: ptr::null(),
                dstSet: set,
                dstBinding: 3,
                dstArrayElement: 0,
                descriptorCount: 1,
                descriptorType: VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
                pImageInfo: &img2,
                pBufferInfo: ptr::null(),
                pTexelBufferView: ptr::null(),
            },
            VkWriteDescriptorSet {
                sType: VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                pNext: ptr::null(),
                dstSet: set,
                dstBinding: 4,
                dstArrayElement: 0,
                descriptorCount: 1,
                descriptorType: VK_DESCRIPTOR_TYPE_SAMPLER,
                pImageInfo: &s0,
                pBufferInfo: ptr::null(),
                pTexelBufferView: ptr::null(),
            },
            VkWriteDescriptorSet {
                sType: VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                pNext: ptr::null(),
                dstSet: set,
                dstBinding: 5,
                dstArrayElement: 0,
                descriptorCount: 1,
                descriptorType: VK_DESCRIPTOR_TYPE_SAMPLER,
                pImageInfo: &s_lin,
                pBufferInfo: ptr::null(),
                pTexelBufferView: ptr::null(),
            },
        ];
        (self.dev_fns.update_descriptor_sets)(
            self.device,
            writes.len() as u32,
            writes.as_ptr(),
            0,
            ptr::null(),
        );
        self.frames[slot_idx].desc_cache.insert(key, set);
        Some(set)
    }

    /// Initialize an offscreen/target color image to transparent black on its very first use
    /// (when its layout is `VK_IMAGE_LAYOUT_UNDEFINED`) so partial sub-rect clears never expose
    /// uninitialized VRAM.
    unsafe fn ensure_color_attachment_ready(&self, cmd: VkCommandBuffer, img: &mut VkImageAlloc) {
        if img.layout == VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL {
            return;
        }
        if img.layout == VK_IMAGE_LAYOUT_UNDEFINED && img.samples == 1 {
            self.cmd_transition_image(
                cmd,
                img.image,
                VK_IMAGE_ASPECT_COLOR_BIT,
                img.mip_levels,
                VK_IMAGE_LAYOUT_UNDEFINED,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            );
            let zero = VkClearColorValue { float32: [0.0; 4] };
            let range = VkImageSubresourceRange {
                aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                baseMipLevel: 0,
                levelCount: img.mip_levels,
                baseArrayLayer: 0,
                layerCount: 1,
            };
            (self.dev_fns.cmd_clear_color_image)(
                cmd,
                img.image,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                &zero,
                1,
                &range,
            );
            self.cmd_transition_image(
                cmd,
                img.image,
                VK_IMAGE_ASPECT_COLOR_BIT,
                img.mip_levels,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            );
            img.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        } else {
            self.transition_alloc(
                cmd,
                img,
                VK_IMAGE_ASPECT_COLOR_BIT,
                VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            );
        }
    }
    /// Clear a freshly allocated multisampled color target (`layout == VK_IMAGE_LAYOUT_UNDEFINED`)
    /// to transparent black via a render pass clear (`vkCmdClearColorImage` does not accept MSAA).
    unsafe fn clear_fresh_msaa_target(
        &mut self,
        cmd: VkCommandBuffer,
        target: &mut VulkanTarget,
    ) -> bool {
        let Some(msaa) = target.msaa_img.as_ref() else {
            return false;
        };
        if msaa.layout != VK_IMAGE_LAYOUT_UNDEFINED {
            return true;
        }
        let m_img = msaa.image;
        let m_w = msaa.width;
        let m_h = msaa.height;
        let samples = target.effective_samples.max(1) as u8;
        let msaa_fb = target.msaa_fb;
        if msaa_fb == 0 {
            return false;
        }
        let has_ds = target.ds_img.is_some();
        if let Some(ds) = target.ds_img.as_mut() {
            self.transition_alloc(
                cmd,
                ds,
                self.stencil_aspect,
                VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
            );
        }
        self.cmd_transition_image(
            cmd,
            m_img,
            VK_IMAGE_ASPECT_COLOR_BIT,
            1,
            VK_IMAGE_LAYOUT_UNDEFINED,
            VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        );
        if let Some(m) = target.msaa_img.as_mut() {
            m.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        }
        let Some(rp) = self.render_pass_for(RenderPassKey {
            samples,
            has_stencil: has_ds,
        }) else {
            return false;
        };
        let rp_bi = VkRenderPassBeginInfo {
            sType: VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            pNext: ptr::null(),
            renderPass: rp,
            framebuffer: msaa_fb,
            renderArea: VkRect2D {
                offset: VkOffset2D { x: 0, y: 0 },
                extent: VkExtent2D {
                    width: m_w,
                    height: m_h,
                },
            },
            clearValueCount: 0,
            pClearValues: ptr::null(),
        };
        (self.dev_fns.cmd_begin_render_pass)(cmd, &rp_bi, VK_SUBPASS_CONTENTS_INLINE);
        let ca = VkClearAttachment {
            aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
            colorAttachment: 0,
            clearValue: VkClearValue {
                color: VkClearColorValue { float32: [0.0; 4] },
            },
        };
        let cr = VkClearRect {
            rect: VkRect2D {
                offset: VkOffset2D { x: 0, y: 0 },
                extent: VkExtent2D {
                    width: m_w,
                    height: m_h,
                },
            },
            baseArrayLayer: 0,
            layerCount: 1,
        };
        (self.dev_fns.cmd_clear_attachments)(cmd, 1, &ca, 1, &cr);
        (self.dev_fns.cmd_end_render_pass)(cmd);
        true
    }
}

impl Drop for VulkanBackend {
    fn drop(&mut self) {
        unsafe {
            self.wait_all_in_flight();

            let dev = self.device;
            let destroy_img = |dev_fns: &VkDeviceFns, img: &mut VkImageAlloc| {
                if img.view != 0 {
                    (dev_fns.destroy_image_view)(dev, img.view, ptr::null());
                    img.view = 0;
                }
                if img.image != 0 {
                    (dev_fns.destroy_image)(dev, img.image, ptr::null());
                    img.image = 0;
                }
                if img.memory != 0 {
                    (dev_fns.free_memory)(dev, img.memory, ptr::null());
                    img.memory = 0;
                }
            };
            let destroy_buf =
                |dev_fns: &VkDeviceFns, slabs: &mut HostSlabPool, buf: &mut VkBufferAlloc| {
                    if buf.mem.slab.is_none() && buf.mem.memory != 0 && !buf.mapped.is_null() {
                        (dev_fns.unmap_memory)(dev, buf.mem.memory);
                    }
                    buf.mapped = ptr::null_mut();
                    if buf.buffer != 0 {
                        (dev_fns.destroy_buffer)(dev, buf.buffer, ptr::null());
                        buf.buffer = 0;
                    }
                    if let Some((sid, off, sz)) = buf.mem.slab.take() {
                        slabs.free(dev, dev_fns, sid, off, sz);
                    } else if buf.mem.memory != 0 {
                        (dev_fns.free_memory)(dev, buf.mem.memory, ptr::null());
                        buf.mem.memory = 0;
                    }
                    buf.capacity = 0;
                };

            for (_, mut te) in self.textures.drain() {
                destroy_img(&self.dev_fns, &mut te.img);
            }
            for (_, mut m) in self.meshes.drain() {
                destroy_buf(&self.dev_fns, &mut self.host_slabs, &mut m.pos);
                destroy_buf(&self.dev_fns, &mut self.host_slabs, &mut m.uv);
                destroy_buf(&self.dev_fns, &mut self.host_slabs, &mut m.idx);
            }
            destroy_buf(&self.dev_fns, &mut self.host_slabs, &mut self.readback_buf);
            for mut l in self.layers.drain(..) {
                if l.fb != 0 {
                    (self.dev_fns.destroy_framebuffer)(dev, l.fb, ptr::null());
                }
                destroy_img(&self.dev_fns, &mut l.color);
                if let Some(mut st) = l.stencil {
                    destroy_img(&self.dev_fns, &mut st);
                }
            }
            if let Some(mut m) = self.mask_offscreen.take() {
                if m.fb != 0 {
                    (self.dev_fns.destroy_framebuffer)(dev, m.fb, ptr::null());
                }
                destroy_img(&self.dev_fns, &mut m.color);
                if let Some(mut st) = m.stencil {
                    destroy_img(&self.dev_fns, &mut st);
                }
            }
            if let Some(mut snap) = self.snapshot_img.take() {
                destroy_img(&self.dev_fns, &mut snap);
            }
            destroy_img(&self.dev_fns, &mut self.dummy_tex);

            for (_, p) in self.pipelines.drain() {
                if p != 0 {
                    (self.dev_fns.destroy_pipeline)(dev, p, ptr::null());
                }
            }
            for (_, rp) in self.render_passes.drain() {
                if rp != 0 {
                    (self.dev_fns.destroy_render_pass)(dev, rp, ptr::null());
                }
            }

            for f in &mut self.frames {
                destroy_buf(&self.dev_fns, &mut self.host_slabs, &mut f.ubo_buf);
                destroy_buf(&self.dev_fns, &mut self.host_slabs, &mut f.vtx_buf);
                for &dp in &f.desc_pools {
                    if dp != 0 {
                        (self.dev_fns.destroy_descriptor_pool)(dev, dp, ptr::null());
                    }
                }
                if f.fence != 0 {
                    (self.dev_fns.destroy_fence)(dev, f.fence, ptr::null());
                }
                if f.cmd_pool != 0 {
                    (self.dev_fns.destroy_command_pool)(dev, f.cmd_pool, ptr::null());
                }
            }
            self.host_slabs.destroy_all(dev, &self.dev_fns);
            if self.upload_pool != 0 {
                (self.dev_fns.destroy_command_pool)(self.device, self.upload_pool, ptr::null());
            }

            for sm in [
                self.sm_mesh_vs,
                self.sm_mesh_fs,
                self.sm_full_vs,
                self.sm_comp_fs,
                self.sm_line_vs,
                self.sm_line_fs,
                self.sm_point_vs,
                self.sm_point_fs,
                self.sm_down_fs,
            ] {
                if sm != 0 {
                    (self.dev_fns.destroy_shader_module)(self.device, sm, ptr::null());
                }
            }
            for s in self.samplers {
                if s != 0 {
                    (self.dev_fns.destroy_sampler)(self.device, s, ptr::null());
                }
            }
            if self.pipeline_layout != 0 {
                (self.dev_fns.destroy_pipeline_layout)(self.device, self.pipeline_layout, ptr::null());
            }
            if self.desc_set_layout != 0 {
                (self.dev_fns.destroy_descriptor_set_layout)(
                    self.device,
                    self.desc_set_layout,
                    ptr::null(),
                );
            }

            if self.owns_device && !self.device.is_null() {
                let _ = (self.dev_fns.queue_wait_idle)(self.queue);
                (self.dev_fns.destroy_device)(self.device, ptr::null());
            }
            if self.owns_instance && !self.instance.is_null() {
                if let Some(di) = self.inst_fns.destroy_instance {
                    di(self.instance, ptr::null());
                }
            }
        }
    }
}

impl GpuBackend for VulkanBackend {
    type Target = VulkanTarget;

    fn backend_kind(&self) -> i32 {
        BACKEND_VULKAN
    }

    fn adapter_name_cstr(&self) -> &CStr {
        &self.adapter_name
    }

    fn upload_texture(&mut self, mips: &[MipLevel<'_>], filtering: i32) -> Option<u32> {
        if self.device_lost {
            return None;
        }
        let first = mips.first()?;
        if first.width == 0 || first.height == 0 {
            return None;
        }
        unsafe {
            self.reclaim_completed();
            if self.device_lost {
                return None;
            }
            let mut img = self.create_image_alloc(
                first.width,
                first.height,
                mips.len() as u32,
                1,
                self.color_format,
                VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                VK_IMAGE_ASPECT_COLOR_BIT,
            )?;
            if !self.upload_image_mips_async(&mut img, mips, false) {
                self.destroy_image_alloc(&mut img);
                return None;
            }
            let id = self.next_tex_id;
            self.next_tex_id = self.next_tex_id.checked_add(1)?;
            self.textures.insert(id, VkTextureEntry { img, filtering });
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
        if self.device_lost {
            return false;
        }
        let Some(entry) = self.textures.get(&tex_id) else {
            return false;
        };
        if w == 0
            || h == 0
            || x.checked_add(w).is_none_or(|x1| x1 > entry.img.width)
            || y.checked_add(h).is_none_or(|y1| y1 > entry.img.height)
        {
            return false;
        }
        let Some(byte_len) = (w as usize)
            .checked_mul(h as usize)
            .and_then(|px| px.checked_mul(4))
        else {
            return false;
        };
        if bgra_premul.len() < byte_len {
            return false;
        }
        let image = entry.img.image;
        let mip_levels = entry.img.mip_levels;
        let cur_layout = entry.img.layout;

        unsafe {
            self.reclaim_completed();
            if self.device_lost {
                return false;
            }
            let Some(mut staging) = self.create_staging_buffer(byte_len.max(16)) else {
                return false;
            };
            let dst = std::slice::from_raw_parts_mut(staging.mapped, byte_len);
            if self.color_format == VK_FORMAT_R8G8B8A8_UNORM {
                rgba_from_bgra_copy(&bgra_premul[..byte_len], dst);
            } else {
                dst.copy_from_slice(&bgra_premul[..byte_len]);
            }
            if staging.mem.slab.is_none() && staging.mem.memory != 0 && !staging.mapped.is_null() {
                (self.dev_fns.unmap_memory)(self.device, staging.mem.memory);
            }
            staging.mapped = ptr::null_mut();

            let Some((cmd, fence)) = self.alloc_upload_cmd_and_fence() else {
                self.destroy_buffer_alloc(&mut staging);
                return false;
            };
            self.cmd_transition_image(
                cmd,
                image,
                VK_IMAGE_ASPECT_COLOR_BIT,
                mip_levels,
                cur_layout,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            );
            let region = VkBufferImageCopy {
                bufferOffset: 0,
                bufferRowLength: 0,
                bufferImageHeight: 0,
                imageSubresource: VkImageSubresourceLayers {
                    aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                    mipLevel: 0,
                    baseArrayLayer: 0,
                    layerCount: 1,
                },
                imageOffset: VkOffset3D {
                    x: x as i32,
                    y: y as i32,
                    z: 0,
                },
                imageExtent: VkExtent3D {
                    width: w,
                    height: h,
                    depth: 1,
                },
            };
            (self.dev_fns.cmd_copy_buffer_to_image)(
                cmd,
                staging.buffer,
                image,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                1,
                &region,
            );
            self.cmd_transition_image(
                cmd,
                image,
                VK_IMAGE_ASPECT_COLOR_BIT,
                mip_levels,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            );
            let er = (self.dev_fns.end_command_buffer)(cmd);
            if !self.check_vk(er) {
                (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
                (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &cmd);
                self.destroy_buffer_alloc(&mut staging);
                return false;
            }
            let si = VkSubmitInfo {
                sType: VK_STRUCTURE_TYPE_SUBMIT_INFO,
                pNext: ptr::null(),
                waitSemaphoreCount: 0,
                pWaitSemaphores: ptr::null(),
                pWaitDstStageMask: ptr::null(),
                commandBufferCount: 1,
                pCommandBuffers: &cmd,
                signalSemaphoreCount: 0,
                pSignalSemaphores: ptr::null(),
            };
            let sr = (self.dev_fns.queue_submit)(self.queue, 1, &si, fence);
            if !self.check_vk(sr) {
                (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
                (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &cmd);
                self.destroy_buffer_alloc(&mut staging);
                return false;
            }
            let seq = self.next_seq;
            self.next_seq += 1;
            if let Some(te) = self.textures.get_mut(&tex_id) {
                te.img.layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
            }
            self.pending_uploads.push_back(PendingUpload {
                fence,
                cmd_buf: cmd,
                staging_buf: staging.buffer,
                staging_mem: staging.mem,
                seq,
            });
        }
        true
    }

    fn set_texture_filtering(&mut self, tex_id: u32, filtering: i32) -> bool {
        let Some(te) = self.textures.get_mut(&tex_id) else {
            return false;
        };
        te.filtering = filtering;
        true
    }

    fn free_texture(&mut self, tex_id: u32) {
        if let Some(te) = self.textures.remove(&tex_id) {
            let seq = self.pending_retire_seq();
            self.retire_image_alloc(te.img, seq);
        }
    }

    fn sync_mesh(
        &mut self,
        mesh_id: u32,
        positions: Option<&[f32]>,
        uvs: Option<&[f32]>,
        indices: Option<&[u32]>,
    ) -> bool {
        if mesh_id == 0 || self.device_lost {
            return false;
        }
        unsafe {
            self.reclaim_completed();
            if self.device_lost {
                return false;
            }
            let completed = self.completed_seq;
            let existing_idle = self
                .meshes
                .get(&mesh_id)
                .is_some_and(|m| m.last_draw_seq <= completed);

            let mut new_pos: Option<VkBufferAlloc> = None;
            if let Some(p) = positions {
                let bytes = std::slice::from_raw_parts(p.as_ptr() as *const u8, p.len() * 4);
                let fits = existing_idle
                    && self
                        .meshes
                        .get(&mesh_id)
                        .is_some_and(|m| m.pos.buffer != 0 && bytes.len() <= m.pos.capacity);
                if fits {
                    if let Some(m) = self.meshes.get(&mesh_id) {
                        if !bytes.is_empty() {
                            ptr::copy_nonoverlapping(bytes.as_ptr(), m.pos.mapped, bytes.len());
                        }
                    }
                } else if !bytes.is_empty() {
                    let Some(alloc) = self.create_host_buffer(
                        bytes.len().next_power_of_two().max(256),
                        VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
                    ) else {
                        return false;
                    };
                    ptr::copy_nonoverlapping(bytes.as_ptr(), alloc.mapped, bytes.len());
                    new_pos = Some(alloc);
                }
            }

            let mut new_uv: Option<VkBufferAlloc> = None;
            if let Some(u) = uvs {
                let bytes = std::slice::from_raw_parts(u.as_ptr() as *const u8, u.len() * 4);
                let fits = existing_idle
                    && self
                        .meshes
                        .get(&mesh_id)
                        .is_some_and(|m| m.uv.buffer != 0 && bytes.len() <= m.uv.capacity);
                if fits {
                    if let Some(m) = self.meshes.get(&mesh_id) {
                        if !bytes.is_empty() {
                            ptr::copy_nonoverlapping(bytes.as_ptr(), m.uv.mapped, bytes.len());
                        }
                    }
                } else if !bytes.is_empty() {
                    let Some(alloc) = self.create_host_buffer(
                        bytes.len().next_power_of_two().max(256),
                        VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
                    ) else {
                        if let Some(mut a) = new_pos {
                            self.destroy_buffer_alloc(&mut a);
                        }
                        return false;
                    };
                    ptr::copy_nonoverlapping(bytes.as_ptr(), alloc.mapped, bytes.len());
                    new_uv = Some(alloc);
                }
            }

            let mut new_idx: Option<(VkBufferAlloc, u32)> = None;
            let mut idx_in_place: Option<u32> = None;
            if let Some(idx) = indices {
                let bytes = std::slice::from_raw_parts(idx.as_ptr() as *const u8, idx.len() * 4);
                let fits = existing_idle
                    && self
                        .meshes
                        .get(&mesh_id)
                        .is_some_and(|m| m.idx.buffer != 0 && bytes.len() <= m.idx.capacity);
                if fits {
                    if let Some(m) = self.meshes.get(&mesh_id) {
                        if !bytes.is_empty() {
                            ptr::copy_nonoverlapping(bytes.as_ptr(), m.idx.mapped, bytes.len());
                        }
                    }
                    idx_in_place = Some(idx.len() as u32);
                } else if !bytes.is_empty() {
                    let Some(alloc) = self.create_host_buffer(
                        bytes.len().next_power_of_two().max(256),
                        VK_BUFFER_USAGE_INDEX_BUFFER_BIT,
                    ) else {
                        if let Some(mut a) = new_pos {
                            self.destroy_buffer_alloc(&mut a);
                        }
                        if let Some(mut a) = new_uv {
                            self.destroy_buffer_alloc(&mut a);
                        }
                        return false;
                    };
                    ptr::copy_nonoverlapping(bytes.as_ptr(), alloc.mapped, bytes.len());
                    new_idx = Some((alloc, idx.len() as u32));
                } else {
                    idx_in_place = Some(0);
                }
            }

            let mut to_retire: Vec<(VkBufferAlloc, u64)> = Vec::new();
            let entry = self.meshes.entry(mesh_id).or_default();
            let last_seq = entry.last_draw_seq;

            if let Some(alloc) = new_pos {
                let old = std::mem::replace(&mut entry.pos, alloc);
                if old.buffer != 0 {
                    to_retire.push((old, last_seq));
                }
            }
            if let Some(alloc) = new_uv {
                let old = std::mem::replace(&mut entry.uv, alloc);
                if old.buffer != 0 {
                    to_retire.push((old, last_seq));
                }
            }
            if let Some(cnt) = idx_in_place {
                entry.idx_count = cnt;
            } else if let Some((alloc, cnt)) = new_idx {
                let old = std::mem::replace(&mut entry.idx, alloc);
                if old.buffer != 0 {
                    to_retire.push((old, last_seq));
                }
                entry.idx_count = cnt;
            }
            for (old, seq) in to_retire {
                self.retire_buffer_alloc(old, seq);
            }
        }
        true
    }

    fn free_mesh(&mut self, mesh_id: u32) {
        if let Some(m) = self.meshes.remove(&mesh_id) {
            let seq = m.last_draw_seq;
            self.retire_buffer_alloc(m.pos, seq);
            self.retire_buffer_alloc(m.uv, seq);
            self.retire_buffer_alloc(m.idx, seq);
        }
    }

    fn create_target(&mut self) -> Option<Self::Target> {
        Some(VulkanTarget {
            capacity_width: 0,
            capacity_height: 0,
            effective_samples: 1,
            effective_scale: 1,
            resolve_img: VkImageAlloc::default(),
            resolve_fb: 0,
            resolve_no_ds_fb: 0,
            msaa_img: None,
            msaa_fb: 0,
            ssaa_img: None,
            ssaa_fb: 0,
            ds_img: None,
            external_layout: VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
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
        if self.device_lost {
            return None;
        }
        let max_img = if self.limits.maxImageDimension2D > 0 {
            self.limits.maxImageDimension2D
        } else {
            2048
        };
        let max_w = if self.limits.maxFramebufferWidth > 0 {
            max_img.min(self.limits.maxFramebufferWidth)
        } else {
            max_img
        };
        let max_h = if self.limits.maxFramebufferHeight > 0 {
            max_img.min(self.limits.maxFramebufferHeight)
        } else {
            max_img
        };

        let w = width.max(1);
        let h = height.max(1);
        if w > max_w || h > max_h {
            return None;
        }
        let raw_w = w.max(target.capacity_width);
        let raw_h = h.max(target.capacity_height);
        let cap_w = raw_w
            .checked_add(63)
            .map(|v| (v / 64) * 64)
            .unwrap_or(max_w)
            .min(max_w);
        let cap_h = raw_h
            .checked_add(63)
            .map(|v| (v / 64) * 64)
            .unwrap_or(max_h)
            .min(max_h);
        if cap_w < w || cap_h < h {
            return None;
        }

        let eff_scale = if scale >= 2
            && cap_w.checked_mul(2).is_some_and(|w2| w2 <= max_w)
            && cap_h.checked_mul(2).is_some_and(|h2| h2 <= max_h)
            && cap_w <= 8192
            && cap_h <= 8192
        {
            2
        } else {
            1
        };
        let eff_samples = unsafe {
            if eff_scale > 1 || samples <= 1 {
                1
            } else if samples >= 8 && self.supports_msaa(8) {
                8
            } else if samples >= 4 && self.supports_msaa(4) {
                4
            } else {
                1
            }
        };

        let needs_rebuild = target.resolve_img.image == 0
            || cap_w != target.capacity_width
            || cap_h != target.capacity_height
            || eff_samples != target.effective_samples
            || eff_scale != target.effective_scale;

        if needs_rebuild {
            unsafe {
                self.reclaim_completed();
                self.release_target_resources(target);

                let resolve_img = self.create_image_alloc(
                    cap_w,
                    cap_h,
                    1,
                    1,
                    self.color_format,
                    VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                        | VK_IMAGE_USAGE_SAMPLED_BIT
                        | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                        | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                    VK_IMAGE_ASPECT_COLOR_BIT,
                )?;
                let resolve_view = resolve_img.view;
                target.resolve_img = resolve_img;
                target.external_layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

                let draw_w = cap_w * eff_scale;
                let draw_h = cap_h * eff_scale;

                let Some(ds_img) = self.create_image_alloc(
                    draw_w,
                    draw_h,
                    1,
                    eff_samples,
                    self.stencil_format,
                    VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
                    self.stencil_aspect,
                ) else {
                    self.release_target_resources(target);
                    return None;
                };
                let ds_view = ds_img.view;
                target.ds_img = Some(ds_img);

                if eff_samples > 1 {
                    let Some(msaa_img) = self.create_image_alloc(
                        draw_w,
                        draw_h,
                        1,
                        eff_samples,
                        self.color_format,
                        VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                        VK_IMAGE_ASPECT_COLOR_BIT,
                    ) else {
                        self.release_target_resources(target);
                        return None;
                    };
                    let Some(msaa_fb) =
                        self.create_fb(msaa_img.view, Some(ds_view), eff_samples as u8, draw_w, draw_h)
                    else {
                        let mut m = msaa_img;
                        self.destroy_image_alloc(&mut m);
                        self.release_target_resources(target);
                        return None;
                    };
                    target.msaa_img = Some(msaa_img);
                    target.msaa_fb = msaa_fb;
                } else if eff_scale > 1 {
                    let Some(ssaa_img) = self.create_image_alloc(
                        draw_w,
                        draw_h,
                        1,
                        1,
                        self.color_format,
                        VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                            | VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                            | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                        VK_IMAGE_ASPECT_COLOR_BIT,
                    ) else {
                        self.release_target_resources(target);
                        return None;
                    };
                    let Some(ssaa_fb) =
                        self.create_fb(ssaa_img.view, Some(ds_view), 1, draw_w, draw_h)
                    else {
                        let mut s = ssaa_img;
                        self.destroy_image_alloc(&mut s);
                        self.release_target_resources(target);
                        return None;
                    };
                    let Some(res_no_ds) = self.create_fb(resolve_view, None, 1, cap_w, cap_h) else {
                        self.retire_fb(ssaa_fb, self.pending_retire_seq());
                        let mut s = ssaa_img;
                        self.destroy_image_alloc(&mut s);
                        self.release_target_resources(target);
                        return None;
                    };
                    target.ssaa_img = Some(ssaa_img);
                    target.ssaa_fb = ssaa_fb;
                    target.resolve_no_ds_fb = res_no_ds;
                } else {
                    let Some(res_fb) = self.create_fb(resolve_view, Some(ds_view), 1, cap_w, cap_h)
                    else {
                        self.release_target_resources(target);
                        return None;
                    };
                    target.resolve_fb = res_fb;
                }

                target.capacity_width = cap_w;
                target.capacity_height = cap_h;
                target.effective_samples = eff_samples;
                target.effective_scale = eff_scale;
            }
        }

        Some(TargetInfo {
            native_texture: target.resolve_img.image,
            capacity_width: target.capacity_width,
            capacity_height: target.capacity_height,
            native_format: self.color_format as i32,
            effective_samples: target.effective_samples,
            effective_scale: target.effective_scale,
        })
    }

    fn notify_target_state(&mut self, target: &mut Self::Target, native_state: u32) {
        match native_state {
            VK_IMAGE_LAYOUT_UNDEFINED => {
                // Host discarded/undefined contents; preserve a valid target layout for external handoff.
                target.resolve_img.layout = VK_IMAGE_LAYOUT_UNDEFINED;
                if matches!(
                    target.external_layout,
                    VK_IMAGE_LAYOUT_GENERAL
                        | VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL
                        | VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
                        | VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
                        | VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL
                        | VK_IMAGE_LAYOUT_PRESENT_SRC_KHR
                ) {
                    // keep existing valid external_layout
                } else {
                    target.external_layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                }
            }
            VK_IMAGE_LAYOUT_GENERAL
            | VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL
            | VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
            | VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
            | VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL
            | VK_IMAGE_LAYOUT_PRESENT_SRC_KHR => {
                target.external_layout = native_state;
                target.resolve_img.layout = native_state;
            }
            _ => {
                // Reject illegal layouts (e.g. PREINITIALIZED=8, depth/stencil=3/4, unknown values).
            }
        }
    }

    fn read_target_pixels(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        out_rgba_premul: &mut [u8],
    ) -> bool {
        if self.device_lost {
            return false;
        }
        let w = width as usize;
        let h = height as usize;
        let Some(byte_len) = w.checked_mul(h).and_then(|px| px.checked_mul(4)) else {
            return false;
        };
        if target.resolve_img.image == 0
            || w == 0
            || h == 0
            || width > target.capacity_width
            || height > target.capacity_height
            || out_rgba_premul.len() < byte_len
        {
            return false;
        }
        unsafe {
            self.reclaim_completed();
            if self.device_lost {
                return false;
            }
            if self.readback_buf.buffer == 0 || self.readback_buf.capacity < byte_len {
                let new_cap = byte_len.next_power_of_two().max(64 * 1024);
                let Some(new_rb) = self.create_readback_buffer(new_cap) else {
                    return false;
                };
                let mut old = std::mem::replace(&mut self.readback_buf, new_rb);
                self.destroy_buffer_alloc(&mut old);
            }
            let rb_buffer = self.readback_buf.buffer;
            let rb_mapped = self.readback_buf.mapped;

            let Some((cmd, fence)) = self.alloc_upload_cmd_and_fence() else {
                return false;
            };

            let prev_layout = target.resolve_img.layout;
            self.cmd_transition_image(
                cmd,
                target.resolve_img.image,
                VK_IMAGE_ASPECT_COLOR_BIT,
                1,
                prev_layout,
                VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            );
            let region = VkBufferImageCopy {
                bufferOffset: 0,
                bufferRowLength: 0,
                bufferImageHeight: 0,
                imageSubresource: VkImageSubresourceLayers {
                    aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                    mipLevel: 0,
                    baseArrayLayer: 0,
                    layerCount: 1,
                },
                imageOffset: VkOffset3D { x: 0, y: 0, z: 0 },
                imageExtent: VkExtent3D {
                    width,
                    height,
                    depth: 1,
                },
            };
            (self.dev_fns.cmd_copy_image_to_buffer)(
                cmd,
                target.resolve_img.image,
                VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                rb_buffer,
                1,
                &region,
            );
            let restore_layout = if prev_layout == VK_IMAGE_LAYOUT_UNDEFINED {
                target.external_layout
            } else {
                prev_layout
            };
            self.cmd_transition_image(
                cmd,
                target.resolve_img.image,
                VK_IMAGE_ASPECT_COLOR_BIT,
                1,
                VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                restore_layout,
            );

            let er = (self.dev_fns.end_command_buffer)(cmd);
            if !self.check_vk(er) {
                (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
                (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &cmd);
                return false;
            }
            let si = VkSubmitInfo {
                sType: VK_STRUCTURE_TYPE_SUBMIT_INFO,
                pNext: ptr::null(),
                waitSemaphoreCount: 0,
                pWaitSemaphores: ptr::null(),
                pWaitDstStageMask: ptr::null(),
                commandBufferCount: 1,
                pCommandBuffers: &cmd,
                signalSemaphoreCount: 0,
                pSignalSemaphores: ptr::null(),
            };
            let sr = (self.dev_fns.queue_submit)(self.queue, 1, &si, fence);
            if !self.check_vk(sr) {
                (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
                (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &cmd);
                return false;
            }

            // Commit layout only after submit succeeded.
            target.resolve_img.layout = restore_layout;

            let wr = (self.dev_fns.wait_for_fences)(self.device, 1, &fence, VK_TRUE, u64::MAX);
            if !self.check_vk(wr) {
                // Keep in-flight fence/cmd/readback buffer alive until GPU drains or Drop runs.
                let mut detached = std::mem::take(&mut self.readback_buf);
                if detached.mem.slab.is_none()
                    && detached.mem.memory != 0
                    && !detached.mapped.is_null()
                {
                    (self.dev_fns.unmap_memory)(self.device, detached.mem.memory);
                }
                detached.mapped = ptr::null_mut();
                let seq = self.next_seq;
                self.next_seq += 1;
                self.pending_uploads.push_back(PendingUpload {
                    fence,
                    cmd_buf: cmd,
                    staging_buf: detached.buffer,
                    staging_mem: detached.mem,
                    seq,
                });
                return false;
            }
            (self.dev_fns.destroy_fence)(self.device, fence, ptr::null());
            (self.dev_fns.free_command_buffers)(self.device, self.upload_pool, 1, &cmd);

            let src = std::slice::from_raw_parts(rb_mapped, byte_len);
            out_rgba_premul[..byte_len].copy_from_slice(src);
            if self.color_format == VK_FORMAT_B8G8R8A8_UNORM {
                bgra_to_rgba_in_place(&mut out_rgba_premul[..byte_len]);
            }
        }
        true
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
        if self.device_lost
            || target.resolve_img.image == 0
            || width == 0
            || height == 0
            || width > target.capacity_width
            || height > target.capacity_height
        {
            return false;
        }
        let scale = target.effective_scale.max(1);
        let (Some(draw_w), Some(draw_h)) = (width.checked_mul(scale), height.checked_mul(scale))
        else {
            return false;
        };
        let clamp_vk_scissor = |rect: [u32; 4], max_w: u32, max_h: u32| -> Option<VkRect2D> {
            if rect[2] == 0 || rect[3] == 0 || rect[0] >= max_w || rect[1] >= max_h {
                return None;
            }
            let x = rect[0].min(i32::MAX as u32);
            let y = rect[1].min(i32::MAX as u32);
            let w = rect[2].min(max_w - x);
            let h = rect[3].min(max_h - y);
            if w == 0 || h == 0 {
                return None;
            }
            Some(VkRect2D {
                offset: VkOffset2D {
                    x: x as i32,
                    y: y as i32,
                },
                extent: VkExtent2D { width: w, height: h },
            })
        };

        unsafe {
            self.reclaim_completed();
            if self.device_lost {
                return false;
            }

            // Acquire next frame slot and wait for its fence if still in flight.
            let slot_idx = self.frame_cursor;
            self.frame_cursor = (self.frame_cursor + 1) % self.frames.len();
            if self.frames[slot_idx].submitted {
                let fence = self.frames[slot_idx].fence;
                let wr = (self.dev_fns.wait_for_fences)(self.device, 1, &fence, VK_TRUE, u64::MAX);
                if !self.check_vk(wr) {
                    return false;
                }
                self.frames[slot_idx].submitted = false;
                let old_bufs: Vec<_> = self.frames[slot_idx].old_buffers.drain(..).collect();
                for (b, m) in old_bufs {
                    self.destroy_buffer_handle(b, m);
                }
            }
            self.reclaim_completed();
            if self.device_lost {
                return false;
            }

            let fence = self.frames[slot_idx].fence;
            let rfr = (self.dev_fns.reset_fences)(self.device, 1, &fence);
            if !self.check_vk(rfr) {
                return false;
            }
            let cmd_pool = self.frames[slot_idx].cmd_pool;
            let rcpr = (self.dev_fns.reset_command_pool)(self.device, cmd_pool, 0);
            if !self.check_vk(rcpr) {
                return false;
            }
            let used_pools = (self.frames[slot_idx].active_desc_pool + 1)
                .min(self.frames[slot_idx].desc_pools.len());
            for pi in 0..used_pools {
                let dp = self.frames[slot_idx].desc_pools[pi];
                let rdp = (self.dev_fns.reset_descriptor_pool)(self.device, dp, 0);
                let _ = self.note_vk_result(rdp);
            }
            self.frames[slot_idx].active_desc_pool = 0;
            self.frames[slot_idx].desc_cache.clear();
            self.frames[slot_idx].ubo_cursor = 0;
            self.frames[slot_idx].vtx_cursor = 0;

            let cmd = self.frames[slot_idx].cmd_buf;
            let upcoming_seq = self.next_seq;
            let bi = VkCommandBufferBeginInfo {
                sType: VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                pNext: ptr::null(),
                flags: VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
                pInheritanceInfo: ptr::null(),
            };
            let bcr = (self.dev_fns.begin_command_buffer)(cmd, &bi);
            if !self.check_vk(bcr) {
                return false;
            }

            // Snapshot layouts so any recording/end/submit error restores exact GPU image layouts.
            let saved_resolve_layout = target.resolve_img.layout;
            let saved_msaa_layout = target.msaa_img.as_ref().map(|m| m.layout);
            let saved_ssaa_layout = target.ssaa_img.as_ref().map(|s| s.layout);
            let saved_ds_layout = target.ds_img.as_ref().map(|d| d.layout);
            let mut saved_offscreen_layouts: HashMap<VkImage, u32> = HashMap::new();
            for l in &self.layers {
                saved_offscreen_layouts.insert(l.color.image, l.color.layout);
                if let Some(ref st) = l.stencil {
                    saved_offscreen_layouts.insert(st.image, st.layout);
                }
            }
            if let Some(ref m) = self.mask_offscreen {
                saved_offscreen_layouts.insert(m.color.image, m.color.layout);
                if let Some(ref st) = m.stencil {
                    saved_offscreen_layouts.insert(st.image, st.layout);
                }
            }
            if let Some(ref s) = self.snapshot_img {
                saved_offscreen_layouts.insert(s.image, s.layout);
            }
            let restore_layouts = |this: &mut Self, target: &mut VulkanTarget| {
                target.resolve_img.layout = saved_resolve_layout;
                if let (Some(m), Some(lay)) = (target.msaa_img.as_mut(), saved_msaa_layout) {
                    m.layout = lay;
                }
                if let (Some(s), Some(lay)) = (target.ssaa_img.as_mut(), saved_ssaa_layout) {
                    s.layout = lay;
                }
                if let (Some(d), Some(lay)) = (target.ds_img.as_mut(), saved_ds_layout) {
                    d.layout = lay;
                }
                for l in &mut this.layers {
                    l.color.layout = saved_offscreen_layouts
                        .get(&l.color.image)
                        .copied()
                        .unwrap_or(VK_IMAGE_LAYOUT_UNDEFINED);
                    if let Some(st) = l.stencil.as_mut() {
                        st.layout = saved_offscreen_layouts
                            .get(&st.image)
                            .copied()
                            .unwrap_or(VK_IMAGE_LAYOUT_UNDEFINED);
                    }
                }
                if let Some(m) = this.mask_offscreen.as_mut() {
                    m.color.layout = saved_offscreen_layouts
                        .get(&m.color.image)
                        .copied()
                        .unwrap_or(VK_IMAGE_LAYOUT_UNDEFINED);
                    if let Some(st) = m.stencil.as_mut() {
                        st.layout = saved_offscreen_layouts
                            .get(&st.image)
                            .copied()
                            .unwrap_or(VK_IMAGE_LAYOUT_UNDEFINED);
                    }
                }
                if let Some(s) = this.snapshot_img.as_mut() {
                    s.layout = saved_offscreen_layouts
                        .get(&s.image)
                        .copied()
                        .unwrap_or(VK_IMAGE_LAYOUT_UNDEFINED);
                }
            };

            // Active render pass tracking
            let mut in_render_pass = false;
            let mut active_pass = PassTarget::Root;
            let mut active_samples: u8 = target.effective_samples.max(1) as u8;
            let mut active_has_stencil = true;
            let mut active_fb_w = draw_w;
            let mut active_fb_h = draw_h;

            let end_rp = |this: &Self, in_rp: &mut bool| {
                if *in_rp {
                    (this.dev_fns.cmd_end_render_pass)(cmd);
                    *in_rp = false;
                }
            };

            let begin_pass_fn = |this: &mut Self,
                                 target: &mut VulkanTarget,
                                 in_rp: &mut bool,
                                 active_pass: &mut PassTarget,
                                 active_samples: &mut u8,
                                 active_has_stencil: &mut bool,
                                 active_fb_w: &mut u32,
                                 active_fb_h: &mut u32,
                                 pass: PassTarget|
             -> bool {
                if *in_rp && *active_pass == pass {
                    return true;
                }
                let prev_was_mask = *in_rp && matches!(*active_pass, PassTarget::Mask);
                end_rp(this, in_rp);
                if prev_was_mask {
                    let mask_tr = this
                        .mask_offscreen
                        .as_ref()
                        .filter(|m| m.color.layout != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                        .map(|m| (m.color.image, m.color.layout));
                    if let Some((img, prev)) = mask_tr {
                        this.cmd_transition_image(
                            cmd,
                            img,
                            VK_IMAGE_ASPECT_COLOR_BIT,
                            1,
                            prev,
                            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        );
                        if let Some(m) = this.mask_offscreen.as_mut() {
                            m.color.layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                        }
                    }
                }

                let (fb, samples, has_st, fb_w, fb_h) = match pass {
                    PassTarget::Root => {
                        if let Some(ds) = target.ds_img.as_mut() {
                            this.transition_alloc(
                                cmd,
                                ds,
                                this.stencil_aspect,
                                VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                            );
                        }
                        if target.effective_samples > 1 {
                            if target.msaa_img.is_none() {
                                return false;
                            }
                            if target
                                .msaa_img
                                .as_ref()
                                .is_some_and(|m| m.layout == VK_IMAGE_LAYOUT_UNDEFINED)
                            {
                                if !this.clear_fresh_msaa_target(cmd, target) {
                                    return false;
                                }
                            } else if let Some(msaa) = target.msaa_img.as_mut() {
                                this.ensure_color_attachment_ready(cmd, msaa);
                            }
                            let msaa = target.msaa_img.as_ref().unwrap();
                            (
                                target.msaa_fb,
                                target.effective_samples as u8,
                                true,
                                msaa.width,
                                msaa.height,
                            )
                        } else if target.effective_scale > 1 {
                            let Some(ssaa) = target.ssaa_img.as_mut() else {
                                return false;
                            };
                            this.ensure_color_attachment_ready(cmd, ssaa);
                            (target.ssaa_fb, 1, true, ssaa.width, ssaa.height)
                        } else {
                            this.ensure_color_attachment_ready(cmd, &mut target.resolve_img);
                            (
                                target.resolve_fb,
                                1,
                                true,
                                target.resolve_img.width,
                                target.resolve_img.height,
                            )
                        }
                    }
                    PassTarget::Layer(d) => {
                        while this.layers.len() <= d as usize {
                            let Some(created) = this.make_offscreen(draw_w, draw_h, true) else {
                                return false;
                            };
                            this.layers.push(created);
                        }
                        if this.layers[d as usize].width < draw_w
                            || this.layers[d as usize].height < draw_h
                        {
                            let nw = draw_w.max(this.layers[d as usize].width).max(64);
                            let nh = draw_h.max(this.layers[d as usize].height).max(64);
                            let Some(replacement) = this.make_offscreen(nw, nh, true) else {
                                return false;
                            };
                            let old = std::mem::replace(&mut this.layers[d as usize], replacement);
                            let seq = this.pending_retire_seq();
                            this.retire_offscreen(old, seq);
                        }

                        let l = &mut this.layers[d as usize];
                        let color_img = l.color.image;
                        let color_layout = l.color.layout;
                        if color_layout != VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL {
                            if color_layout == VK_IMAGE_LAYOUT_UNDEFINED {
                                this.cmd_transition_image(
                                    cmd,
                                    color_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    VK_IMAGE_LAYOUT_UNDEFINED,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                );
                                let zero = VkClearColorValue { float32: [0.0; 4] };
                                let range = VkImageSubresourceRange {
                                    aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                                    baseMipLevel: 0,
                                    levelCount: 1,
                                    baseArrayLayer: 0,
                                    layerCount: 1,
                                };
                                (this.dev_fns.cmd_clear_color_image)(
                                    cmd,
                                    color_img,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                    &zero,
                                    1,
                                    &range,
                                );
                                this.cmd_transition_image(
                                    cmd,
                                    color_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                                );
                            } else {
                                this.cmd_transition_image(
                                    cmd,
                                    color_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    color_layout,
                                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                                );
                            }
                            this.layers[d as usize].color.layout =
                                VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                        }
                        let st_tr = this.layers[d as usize]
                            .stencil
                            .as_ref()
                            .filter(|st| {
                                st.layout != VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
                            })
                            .map(|st| (st.image, st.layout));
                        if let Some((st_img, st_prev)) = st_tr {
                            let asp = this.stencil_aspect;
                            this.cmd_transition_image(
                                cmd,
                                st_img,
                                asp,
                                1,
                                st_prev,
                                VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                            );
                            if let Some(st) = this.layers[d as usize].stencil.as_mut() {
                                st.layout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
                            }
                        }
                        let l = &this.layers[d as usize];
                        (l.fb, 1, l.stencil.is_some(), l.width, l.height)
                    }
                    PassTarget::Mask => {
                        let needs_create = this
                            .mask_offscreen
                            .as_ref()
                            .is_none_or(|m| m.width < draw_w || m.height < draw_h);
                        if needs_create {
                            let nw = this
                                .mask_offscreen
                                .as_ref()
                                .map_or(draw_w, |m| m.width.max(draw_w))
                                .max(64);
                            let nh = this
                                .mask_offscreen
                                .as_ref()
                                .map_or(draw_h, |m| m.height.max(draw_h))
                                .max(64);
                            let Some(replacement) = this.make_offscreen(nw, nh, false) else {
                                return false;
                            };
                            if let Some(old) = this.mask_offscreen.replace(replacement) {
                                let seq = this.pending_retire_seq();
                                this.retire_offscreen(old, seq);
                            }
                        }
                        let (m_img, m_layout, m_fb, m_w, m_h) = {
                            let m = this.mask_offscreen.as_ref().unwrap();
                            (m.color.image, m.color.layout, m.fb, m.width, m.height)
                        };
                        if m_layout != VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL {
                            if m_layout == VK_IMAGE_LAYOUT_UNDEFINED {
                                this.cmd_transition_image(
                                    cmd,
                                    m_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    VK_IMAGE_LAYOUT_UNDEFINED,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                );
                                let zero = VkClearColorValue { float32: [0.0; 4] };
                                let range = VkImageSubresourceRange {
                                    aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                                    baseMipLevel: 0,
                                    levelCount: 1,
                                    baseArrayLayer: 0,
                                    layerCount: 1,
                                };
                                (this.dev_fns.cmd_clear_color_image)(
                                    cmd,
                                    m_img,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                    &zero,
                                    1,
                                    &range,
                                );
                                this.cmd_transition_image(
                                    cmd,
                                    m_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                                );
                            } else {
                                this.cmd_transition_image(
                                    cmd,
                                    m_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    m_layout,
                                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                                );
                            }
                            if let Some(m) = this.mask_offscreen.as_mut() {
                                m.color.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                            }
                        }
                        (m_fb, 1, false, m_w, m_h)
                    }
                };

                let Some(rp) = this.render_pass_for(RenderPassKey {
                    samples,
                    has_stencil: has_st,
                }) else {
                    return false;
                };
                let rp_bi = VkRenderPassBeginInfo {
                    sType: VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
                    pNext: ptr::null(),
                    renderPass: rp,
                    framebuffer: fb,
                    renderArea: VkRect2D {
                        offset: VkOffset2D { x: 0, y: 0 },
                        extent: VkExtent2D {
                            width: draw_w.min(fb_w),
                            height: draw_h.min(fb_h),
                        },
                    },
                    clearValueCount: 0,
                    pClearValues: ptr::null(),
                };
                (this.dev_fns.cmd_begin_render_pass)(cmd, &rp_bi, VK_SUBPASS_CONTENTS_INLINE);
                let vp = VkViewport {
                    x: 0.0,
                    y: 0.0,
                    width: draw_w as f32,
                    height: draw_h as f32,
                    minDepth: 0.0,
                    maxDepth: 1.0,
                };
                (this.dev_fns.cmd_set_viewport)(cmd, 0, 1, &vp);
                *in_rp = true;
                *active_pass = pass;
                *active_samples = samples;
                *active_has_stencil = has_st;
                *active_fb_w = fb_w;
                *active_fb_h = fb_h;
                true
            };

            for op in ops {
                match *op {
                    LowOp::BeginPass {
                        pass,
                        clear_color,
                        clear_stencil,
                    } => {
                        if !begin_pass_fn(
                            self,
                            target,
                            &mut in_render_pass,
                            &mut active_pass,
                            &mut active_samples,
                            &mut active_has_stencil,
                            &mut active_fb_w,
                            &mut active_fb_h,
                            pass,
                        ) {
                            end_rp(self, &mut in_render_pass);
                            let _ = (self.dev_fns.end_command_buffer)(cmd);
                            restore_layouts(self, target);
                            return false;
                        }
                        if let Some(rect) = clear_color {
                            let max_w = draw_w.min(active_fb_w);
                            let max_h = draw_h.min(active_fb_h);
                            // Align offscreen scratch clears (Layer/Mask) to 2x2 fragment-quad
                            // boundaries within renderArea so MSAA drivers (e.g. Mesa Lavapipe)
                            // never read stale pixels from prior draws at odd scissor edges.
                            let align_quad = matches!(pass, PassTarget::Layer(_) | PassTarget::Mask);
                            let x0 = if align_quad {
                                (rect[0] & !1).min(max_w)
                            } else {
                                rect[0].min(max_w)
                            };
                            let y0 = if align_quad {
                                (rect[1] & !1).min(max_h)
                            } else {
                                rect[1].min(max_h)
                            };
                            let x1 = if align_quad {
                                (rect[0].saturating_add(rect[2]).saturating_add(1) & !1).min(max_w)
                            } else {
                                rect[0].saturating_add(rect[2]).min(max_w)
                            };
                            let y1 = if align_quad {
                                (rect[1].saturating_add(rect[3]).saturating_add(1) & !1).min(max_h)
                            } else {
                                rect[1].saturating_add(rect[3]).min(max_h)
                            };
                            if x1 > x0 && y1 > y0 {
                                let ca = VkClearAttachment {
                                    aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                                    colorAttachment: 0,
                                    clearValue: VkClearValue {
                                        color: VkClearColorValue { float32: [0.0; 4] },
                                    },
                                };
                                let cr = VkClearRect {
                                    rect: VkRect2D {
                                        offset: VkOffset2D {
                                            x: x0 as i32,
                                            y: y0 as i32,
                                        },
                                        extent: VkExtent2D {
                                            width: x1 - x0,
                                            height: y1 - y0,
                                        },
                                    },
                                    baseArrayLayer: 0,
                                    layerCount: 1,
                                };
                                (self.dev_fns.cmd_clear_attachments)(cmd, 1, &ca, 1, &cr);
                            }
                        }
                        if clear_stencil && active_has_stencil {
                            let ca = VkClearAttachment {
                                aspectMask: VK_IMAGE_ASPECT_STENCIL_BIT,
                                colorAttachment: 0,
                                clearValue: VkClearValue {
                                    depthStencil: VkClearDepthStencilValue {
                                        depth: 1.0,
                                        stencil: 0,
                                    },
                                },
                            };
                            let cr = VkClearRect {
                                rect: VkRect2D {
                                    offset: VkOffset2D { x: 0, y: 0 },
                                    extent: VkExtent2D {
                                        width: draw_w.min(active_fb_w),
                                        height: draw_h.min(active_fb_h),
                                    },
                                },
                                baseArrayLayer: 0,
                                layerCount: 1,
                            };
                            (self.dev_fns.cmd_clear_attachments)(cmd, 1, &ca, 1, &cr);
                        }
                    }
                    LowOp::ClearStencil => {
                        if in_render_pass && active_has_stencil {
                            let ca = VkClearAttachment {
                                aspectMask: VK_IMAGE_ASPECT_STENCIL_BIT,
                                colorAttachment: 0,
                                clearValue: VkClearValue {
                                    depthStencil: VkClearDepthStencilValue {
                                        depth: 1.0,
                                        stencil: 0,
                                    },
                                },
                            };
                            let cr = VkClearRect {
                                rect: VkRect2D {
                                    offset: VkOffset2D { x: 0, y: 0 },
                                    extent: VkExtent2D {
                                        width: draw_w.min(active_fb_w),
                                        height: draw_h.min(active_fb_h),
                                    },
                                },
                                baseArrayLayer: 0,
                                layerCount: 1,
                            };
                            (self.dev_fns.cmd_clear_attachments)(cmd, 1, &ca, 1, &cr);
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
                        if !in_render_pass || scissor[2] == 0 || scissor[3] == 0 {
                            continue;
                        }
                        let (pos_buf, pos_off, uv_buf, uv_off, idx_buf, idx_off, idx_count) =
                            match source {
                                TriSource::CachedMesh(id) => {
                                    let Some(m) = self.meshes.get_mut(&id) else {
                                        continue;
                                    };
                                    let uv_buf = if m.uv.buffer != 0 {
                                        m.uv.buffer
                                    } else if matches!(shader, MeshShaderMode::SolidColor(_)) {
                                        m.pos.buffer
                                    } else {
                                        continue;
                                    };
                                    if m.idx_count == 0
                                        || m.pos.buffer == 0
                                        || m.idx.buffer == 0
                                    {
                                        continue;
                                    }
                                    m.last_draw_seq = upcoming_seq;
                                    (
                                        m.pos.buffer,
                                        0,
                                        uv_buf,
                                        0,
                                        m.idx.buffer,
                                        0,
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
                                    let Some(pos_slice) = pos_offset
                                        .checked_add(pos_len)
                                        .and_then(|end| scratch.floats.get(pos_offset..end))
                                    else {
                                        continue;
                                    };
                                    let uv_slice = if uv_len > 0 {
                                        let Some(s) = uv_offset
                                            .checked_add(uv_len)
                                            .and_then(|end| scratch.floats.get(uv_offset..end))
                                        else {
                                            continue;
                                        };
                                        s
                                    } else {
                                        pos_slice
                                    };
                                    let Some(idx_slice) = idx_offset
                                        .checked_add(idx_len)
                                        .and_then(|end| scratch.indices.get(idx_offset..end))
                                    else {
                                        continue;
                                    };
                                    let pos_bytes = std::slice::from_raw_parts(
                                        pos_slice.as_ptr() as *const u8,
                                        pos_slice.len() * 4,
                                    );
                                    let uv_bytes = std::slice::from_raw_parts(
                                        uv_slice.as_ptr() as *const u8,
                                        uv_slice.len() * 4,
                                    );
                                    let idx_bytes = std::slice::from_raw_parts(
                                        idx_slice.as_ptr() as *const u8,
                                        idx_slice.len() * 4,
                                    );
                                    let (Some((pb, po)), Some((ub, uo)), Some((ib, io))) = (
                                        self.stage_transient_bytes(slot_idx, pos_bytes, 16),
                                        self.stage_transient_bytes(slot_idx, uv_bytes, 16),
                                        self.stage_transient_bytes(slot_idx, idx_bytes, 16),
                                    ) else {
                                        continue;
                                    };
                                    (pb, po, ub, uo, ib, io, idx_len as u32)
                                }
                            };

                        let (tex_view, samp0) = if texture_id != 0 {
                            let Some(te) = self.textures.get(&texture_id) else {
                                continue;
                            };
                            (te.img.view, self.sampler_for(te, nearest_mag))
                        } else {
                            (self.dummy_tex.view, self.samplers[0])
                        };

                        // Defensively ensure mask_offscreen covers draw_w x draw_h and is in
                        // SHADER_READ_ONLY_OPTIMAL before sampling (prevents OOB textureLoad on dummy_tex).
                        let mut mask_view = self.dummy_tex.view;
                        let mut effective_mask = mask;
                        if !matches!(mask, MaskSampling::None)
                            && !matches!(active_pass, PassTarget::Mask)
                        {
                            let has_valid_mask = self
                                .mask_offscreen
                                .as_ref()
                                .is_some_and(|m| m.width >= draw_w && m.height >= draw_h);
                            if !has_valid_mask {
                                match mask {
                                    MaskSampling::Normal => continue,
                                    MaskSampling::Inverted => effective_mask = MaskSampling::None,
                                    MaskSampling::None => {}
                                }
                            } else {
                                let needs_mask_transition = self.mask_offscreen.as_ref().is_some_and(|m| {
                                    m.color.layout != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
                                });
                                if needs_mask_transition {
                                    let resume_pass = active_pass;
                                    end_rp(self, &mut in_render_pass);
                                    let mask_tr = self
                                        .mask_offscreen
                                        .as_ref()
                                        .map(|m| (m.color.image, m.color.layout));
                                    if let Some((img, prev)) = mask_tr {
                                        self.cmd_transition_image(
                                            cmd,
                                            img,
                                            VK_IMAGE_ASPECT_COLOR_BIT,
                                            1,
                                            prev,
                                            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                        );
                                        if let Some(m) = self.mask_offscreen.as_mut() {
                                            m.color.layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                                        }
                                    }
                                    if !begin_pass_fn(
                                        self,
                                        target,
                                        &mut in_render_pass,
                                        &mut active_pass,
                                        &mut active_samples,
                                        &mut active_has_stencil,
                                        &mut active_fb_w,
                                        &mut active_fb_h,
                                        resume_pass,
                                    ) {
                                        let _ = (self.dev_fns.end_command_buffer)(cmd);
                                        restore_layouts(self, target);
                                        return false;
                                    }
                                }
                                if let Some(ref m) = self.mask_offscreen {
                                    mask_view = m.color.view;
                                }
                            }
                        }

                        let (shader_kind, solid_rgba, surf_view, flip_y, h0, h1, h2) = match shader
                        {
                            MeshShaderMode::Textured => (
                                0,
                                [0.0; 4],
                                self.dummy_tex.view,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::SolidColor(rgba) => (
                                1,
                                rgba,
                                self.dummy_tex.view,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::MaskAlpha => (
                                2,
                                [0.0; 4],
                                self.dummy_tex.view,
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
                                    se.img.view,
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

                        let st_code = match stencil {
                            StencilMode::Disabled => 0,
                            StencilMode::WriteOne => 1,
                            StencilMode::TestEqualOne => 2,
                            StencilMode::InvertEvenOdd => 3,
                            StencilMode::CoverEvenOddAndZero => 4,
                        };
                        let Some(pipe) = self.pipeline_for(PsoKey {
                            program: 0,
                            samples: active_samples,
                            has_stencil: active_has_stencil,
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

                        let uni = ShaderUniforms {
                            v0: transform,
                            v1: [draw_w as f32, draw_h as f32, 0.0, 0.0],
                            v2: solid_rgba,
                            v3: [multiply[0], multiply[1], multiply[2], opacity],
                            v4: [
                                screen[0],
                                screen[1],
                                screen[2],
                                match effective_mask {
                                    MaskSampling::None => 0.0,
                                    MaskSampling::Normal => 1.0,
                                    MaskSampling::Inverted => 2.0,
                                },
                            ],
                            i5: [shader_kind, flip_y, 0, 0],
                            v6: h0,
                            v7: h1,
                            v8: h2,
                        };
                        let Some((ubo_buf, dyn_off)) = self.stage_uniform(slot_idx, &uni) else {
                            continue;
                        };
                        let Some(desc_set) = self.get_or_alloc_desc_set(
                            slot_idx,
                            ubo_buf,
                            tex_view,
                            mask_view,
                            surf_view,
                            samp0,
                        ) else {
                            continue;
                        };

                        let Some(sc) = clamp_vk_scissor(scissor, active_fb_w, active_fb_h) else {
                            continue;
                        };
                        (self.dev_fns.cmd_bind_pipeline)(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
                        (self.dev_fns.cmd_set_scissor)(cmd, 0, 1, &sc);
                        (self.dev_fns.cmd_bind_descriptor_sets)(
                            cmd,
                            VK_PIPELINE_BIND_POINT_GRAPHICS,
                            self.pipeline_layout,
                            0,
                            1,
                            &desc_set,
                            1,
                            &dyn_off,
                        );
                        let vbs = [pos_buf, uv_buf];
                        let voffs = [pos_off, uv_off];
                        (self.dev_fns.cmd_bind_vertex_buffers)(cmd, 0, 2, vbs.as_ptr(), voffs.as_ptr());
                        (self.dev_fns.cmd_bind_index_buffer)(
                            cmd,
                            idx_buf,
                            idx_off,
                            VK_INDEX_TYPE_UINT32,
                        );
                        (self.dev_fns.cmd_draw_indexed)(cmd, idx_count, 1, 0, 0, 0);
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
                        if let PassTarget::Layer(d) = dst {
                            if d == src_depth || d as usize >= self.layers.len() {
                                continue;
                            }
                        }
                        // End current render pass before barriers & snapshot copy/resolve.
                        end_rp(self, &mut in_render_pass);

                        let Some(snap_view) = self.ensure_snapshot(draw_w, draw_h) else {
                            continue;
                        };
                        let (snap_img, snap_w, snap_h, snap_layout) = {
                            let s = self.snapshot_img.as_ref().unwrap();
                            (s.image, s.width, s.height, s.layout)
                        };

                        // Transition source layer -> SHADER_READ_ONLY_OPTIMAL
                        {
                            let (img, prev) = {
                                let l = &self.layers[src_depth as usize];
                                (l.color.image, l.color.layout)
                            };
                            if prev != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL {
                                self.cmd_transition_image(
                                    cmd,
                                    img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    prev,
                                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                );
                                self.layers[src_depth as usize].color.layout =
                                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                            }
                        }
                        let src_view = self.layers[src_depth as usize].color.view;

                        // Snapshot `dst` within clamped `scissor` into `self.snapshot_img`.
                        match dst {
                            PassTarget::Root if target.effective_samples > 1 => {
                                if target
                                    .msaa_img
                                    .as_ref()
                                    .is_some_and(|m| m.layout == VK_IMAGE_LAYOUT_UNDEFINED)
                                    && !self.clear_fresh_msaa_target(cmd, target)
                                {
                                    let _ = (self.dev_fns.end_command_buffer)(cmd);
                                    restore_layouts(self, target);
                                    return false;
                                }
                                let Some(msaa) = target.msaa_img.as_mut() else {
                                    continue;
                                };
                                let max_w = msaa.width.min(snap_w);
                                let max_h = msaa.height.min(snap_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                self.cmd_transition_image(
                                    cmd,
                                    snap_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    snap_layout,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                );
                                if left < right && top < bottom {
                                    let m_img = msaa.image;
                                    let m_prev = msaa.layout;
                                    self.cmd_transition_image(
                                        cmd,
                                        m_img,
                                        VK_IMAGE_ASPECT_COLOR_BIT,
                                        1,
                                        m_prev,
                                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                    );
                                    let res_region = VkImageResolve {
                                        srcSubresource: VkImageSubresourceLayers {
                                            aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                                            mipLevel: 0,
                                            baseArrayLayer: 0,
                                            layerCount: 1,
                                        },
                                        srcOffset: VkOffset3D {
                                            x: left as i32,
                                            y: top as i32,
                                            z: 0,
                                        },
                                        dstSubresource: VkImageSubresourceLayers {
                                            aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                                            mipLevel: 0,
                                            baseArrayLayer: 0,
                                            layerCount: 1,
                                        },
                                        dstOffset: VkOffset3D {
                                            x: left as i32,
                                            y: top as i32,
                                            z: 0,
                                        },
                                        extent: VkExtent3D {
                                            width: right - left,
                                            height: bottom - top,
                                            depth: 1,
                                        },
                                    };
                                    (self.dev_fns.cmd_resolve_image)(
                                        cmd,
                                        m_img,
                                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                        snap_img,
                                        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                        1,
                                        &res_region,
                                    );
                                    self.cmd_transition_image(
                                        cmd,
                                        m_img,
                                        VK_IMAGE_ASPECT_COLOR_BIT,
                                        1,
                                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                        VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                                    );
                                    msaa.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                                }
                                self.cmd_transition_image(
                                    cmd,
                                    snap_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                );
                                self.snapshot_img.as_mut().unwrap().layout =
                                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                            }
                            PassTarget::Root => {
                                let dst_alloc = if target.effective_scale > 1 {
                                    let Some(ssaa) = target.ssaa_img.as_mut() else {
                                        continue;
                                    };
                                    ssaa
                                } else {
                                    &mut target.resolve_img
                                };
                                let max_w = dst_alloc.width.min(snap_w);
                                let max_h = dst_alloc.height.min(snap_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                self.cmd_transition_image(
                                    cmd,
                                    snap_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    snap_layout,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                );
                                if left < right && top < bottom {
                                    let d_img = dst_alloc.image;
                                    let d_prev = dst_alloc.layout;
                                    self.cmd_transition_image(
                                        cmd,
                                        d_img,
                                        VK_IMAGE_ASPECT_COLOR_BIT,
                                        1,
                                        d_prev,
                                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                    );
                                    let copy = VkImageCopy {
                                        srcSubresource: VkImageSubresourceLayers {
                                            aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                                            mipLevel: 0,
                                            baseArrayLayer: 0,
                                            layerCount: 1,
                                        },
                                        srcOffset: VkOffset3D {
                                            x: left as i32,
                                            y: top as i32,
                                            z: 0,
                                        },
                                        dstSubresource: VkImageSubresourceLayers {
                                            aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                                            mipLevel: 0,
                                            baseArrayLayer: 0,
                                            layerCount: 1,
                                        },
                                        dstOffset: VkOffset3D {
                                            x: left as i32,
                                            y: top as i32,
                                            z: 0,
                                        },
                                        extent: VkExtent3D {
                                            width: right - left,
                                            height: bottom - top,
                                            depth: 1,
                                        },
                                    };
                                    (self.dev_fns.cmd_copy_image)(
                                        cmd,
                                        d_img,
                                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                        snap_img,
                                        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                        1,
                                        &copy,
                                    );
                                    self.cmd_transition_image(
                                        cmd,
                                        d_img,
                                        VK_IMAGE_ASPECT_COLOR_BIT,
                                        1,
                                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                        VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                                    );
                                    dst_alloc.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                                }
                                self.cmd_transition_image(
                                    cmd,
                                    snap_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                );
                                self.snapshot_img.as_mut().unwrap().layout =
                                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                            }
                            PassTarget::Layer(d) => {
                                if d as usize >= self.layers.len() {
                                    continue;
                                }
                                let (d_img, d_w, d_h, d_prev) = {
                                    let l = &self.layers[d as usize];
                                    (l.color.image, l.width, l.height, l.color.layout)
                                };
                                let max_w = d_w.min(snap_w);
                                let max_h = d_h.min(snap_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                self.cmd_transition_image(
                                    cmd,
                                    snap_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    snap_layout,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                );
                                if left < right && top < bottom {
                                    self.cmd_transition_image(
                                        cmd,
                                        d_img,
                                        VK_IMAGE_ASPECT_COLOR_BIT,
                                        1,
                                        d_prev,
                                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                    );
                                    let copy = VkImageCopy {
                                        srcSubresource: VkImageSubresourceLayers {
                                            aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                                            mipLevel: 0,
                                            baseArrayLayer: 0,
                                            layerCount: 1,
                                        },
                                        srcOffset: VkOffset3D {
                                            x: left as i32,
                                            y: top as i32,
                                            z: 0,
                                        },
                                        dstSubresource: VkImageSubresourceLayers {
                                            aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                                            mipLevel: 0,
                                            baseArrayLayer: 0,
                                            layerCount: 1,
                                        },
                                        dstOffset: VkOffset3D {
                                            x: left as i32,
                                            y: top as i32,
                                            z: 0,
                                        },
                                        extent: VkExtent3D {
                                            width: right - left,
                                            height: bottom - top,
                                            depth: 1,
                                        },
                                    };
                                    (self.dev_fns.cmd_copy_image)(
                                        cmd,
                                        d_img,
                                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                        snap_img,
                                        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                        1,
                                        &copy,
                                    );
                                    self.cmd_transition_image(
                                        cmd,
                                        d_img,
                                        VK_IMAGE_ASPECT_COLOR_BIT,
                                        1,
                                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                        VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                                    );
                                    self.layers[d as usize].color.layout =
                                        VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                                }
                                self.cmd_transition_image(
                                    cmd,
                                    snap_img,
                                    VK_IMAGE_ASPECT_COLOR_BIT,
                                    1,
                                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                );
                                self.snapshot_img.as_mut().unwrap().layout =
                                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                            }
                            PassTarget::Mask => continue,
                        }

                        // Ensure mask is in SHADER_READ_ONLY_OPTIMAL if used
                        let mut mask_view = self.dummy_tex.view;
                        if !matches!(mask, MaskSampling::None) {
                            let mask_info = self
                                .mask_offscreen
                                .as_ref()
                                .map(|m| (m.color.image, m.color.layout, m.color.view));
                            if let Some((img, prev, view)) = mask_info {
                                if prev != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL {
                                    self.cmd_transition_image(
                                        cmd,
                                        img,
                                        VK_IMAGE_ASPECT_COLOR_BIT,
                                        1,
                                        prev,
                                        VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                    );
                                    if let Some(m) = self.mask_offscreen.as_mut() {
                                        m.color.layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                                    }
                                }
                                mask_view = view;
                            }
                        }

                        // Begin render pass on `dst` and draw fullscreen composite triangle
                        if !begin_pass_fn(
                            self,
                            target,
                            &mut in_render_pass,
                            &mut active_pass,
                            &mut active_samples,
                            &mut active_has_stencil,
                            &mut active_fb_w,
                            &mut active_fb_h,
                            dst,
                        ) {
                            let _ = (self.dev_fns.end_command_buffer)(cmd);
                            restore_layouts(self, target);
                            return false;
                        }

                        let Some(pipe) = self.pipeline_for(PsoKey {
                            program: 1,
                            samples: active_samples,
                            has_stencil: active_has_stencil,
                            blend: 0,
                            cull: 0,
                            stencil: 0,
                            color_write: true,
                        }) else {
                            continue;
                        };
                        let uni = ShaderUniforms {
                            v0: [0.0; 4],
                            v1: [multiply[0], multiply[1], multiply[2], opacity],
                            v2: [screen[0], screen[1], screen[2], 0.0],
                            v3: [0.0; 4],
                            v4: [0.0; 4],
                            i5: [
                                color_mode as i32,
                                alpha_mode as i32,
                                if matches!(mask, MaskSampling::None) { 0 } else { 1 },
                                if matches!(mask, MaskSampling::Inverted) { 1 } else { 0 },
                            ],
                            v6: [0.0; 4],
                            v7: [0.0; 4],
                            v8: [0.0; 4],
                        };
                        let Some((ubo_buf, dyn_off)) = self.stage_uniform(slot_idx, &uni) else {
                            continue;
                        };
                        let Some(desc_set) = self.get_or_alloc_desc_set(
                            slot_idx,
                            ubo_buf,
                            src_view,
                            snap_view,
                            mask_view,
                            self.samplers[1],
                        ) else {
                            continue;
                        };
                        let Some(sc) = clamp_vk_scissor(scissor, active_fb_w, active_fb_h) else {
                            continue;
                        };
                        (self.dev_fns.cmd_bind_pipeline)(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
                        (self.dev_fns.cmd_set_scissor)(cmd, 0, 1, &sc);
                        (self.dev_fns.cmd_bind_descriptor_sets)(
                            cmd,
                            VK_PIPELINE_BIND_POINT_GRAPHICS,
                            self.pipeline_layout,
                            0,
                            1,
                            &desc_set,
                            1,
                            &dyn_off,
                        );
                        (self.dev_fns.cmd_draw)(cmd, 3, 1, 0, 0);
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
                        if !in_render_pass || seg_count == 0 || scissor[2] == 0 || scissor[3] == 0 {
                            continue;
                        }
                        let Some(seg_floats) = seg_count
                            .checked_mul(4)
                            .and_then(|n| seg_offset.checked_add(n))
                            .and_then(|end| scratch.floats.get(seg_offset..end))
                        else {
                            continue;
                        };
                        let seg_bytes = std::slice::from_raw_parts(
                            seg_floats.as_ptr() as *const u8,
                            seg_floats.len() * 4,
                        );
                        let Some((vb, vb_off)) = self.stage_transient_bytes(slot_idx, seg_bytes, 16)
                        else {
                            continue;
                        };
                        let st_code = if once_stencil && active_has_stencil { 5 } else { 0 };
                        let Some(pipe) = self.pipeline_for(PsoKey {
                            program: 2,
                            samples: active_samples,
                            has_stencil: active_has_stencil,
                            blend: 1,
                            cull: 0,
                            stencil: st_code,
                            color_write: true,
                        }) else {
                            continue;
                        };
                        let uni = ShaderUniforms {
                            v0: transform,
                            v1: [
                                draw_w as f32,
                                draw_h as f32,
                                width_px,
                                if once_stencil { 1.0 } else { 0.0 },
                            ],
                            v2: color_premul,
                            v3: [0.0; 4],
                            v4: [0.0; 4],
                            i5: [0; 4],
                            v6: [0.0; 4],
                            v7: [0.0; 4],
                            v8: [0.0; 4],
                        };
                        let Some((ubo_buf, dyn_off)) = self.stage_uniform(slot_idx, &uni) else {
                            continue;
                        };
                        let Some(desc_set) = self.get_or_alloc_desc_set(
                            slot_idx,
                            ubo_buf,
                            self.dummy_tex.view,
                            self.dummy_tex.view,
                            self.dummy_tex.view,
                            self.samplers[1],
                        ) else {
                            continue;
                        };
                        let Some(sc) = clamp_vk_scissor(scissor, active_fb_w, active_fb_h) else {
                            continue;
                        };
                        (self.dev_fns.cmd_bind_pipeline)(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
                        (self.dev_fns.cmd_set_scissor)(cmd, 0, 1, &sc);
                        (self.dev_fns.cmd_bind_descriptor_sets)(
                            cmd,
                            VK_PIPELINE_BIND_POINT_GRAPHICS,
                            self.pipeline_layout,
                            0,
                            1,
                            &desc_set,
                            1,
                            &dyn_off,
                        );
                        (self.dev_fns.cmd_bind_vertex_buffers)(cmd, 0, 1, &vb, &vb_off);
                        (self.dev_fns.cmd_draw)(cmd, 4, seg_count as u32, 0, 0);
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
                        if !in_render_pass || pt_count == 0 || scissor[2] == 0 || scissor[3] == 0 {
                            continue;
                        }
                        let Some(pt_floats) = pt_count
                            .checked_mul(2)
                            .and_then(|n| pt_offset.checked_add(n))
                            .and_then(|end| scratch.floats.get(pt_offset..end))
                        else {
                            continue;
                        };
                        let pt_bytes = std::slice::from_raw_parts(
                            pt_floats.as_ptr() as *const u8,
                            pt_floats.len() * 4,
                        );
                        let Some((vb, vb_off)) = self.stage_transient_bytes(slot_idx, pt_bytes, 16)
                        else {
                            continue;
                        };
                        let st_code = if once_stencil && active_has_stencil { 5 } else { 0 };
                        let Some(pipe) = self.pipeline_for(PsoKey {
                            program: 3,
                            samples: active_samples,
                            has_stencil: active_has_stencil,
                            blend: 1,
                            cull: 0,
                            stencil: st_code,
                            color_write: true,
                        }) else {
                            continue;
                        };
                        let uni = ShaderUniforms {
                            v0: transform,
                            v1: [draw_w as f32, draw_h as f32, radius_px, ring_px],
                            v2: fill_premul,
                            v3: stroke_premul,
                            v4: [if once_stencil { 1.0 } else { 0.0 }, 0.0, 0.0, 0.0],
                            i5: [0; 4],
                            v6: [0.0; 4],
                            v7: [0.0; 4],
                            v8: [0.0; 4],
                        };
                        let Some((ubo_buf, dyn_off)) = self.stage_uniform(slot_idx, &uni) else {
                            continue;
                        };
                        let Some(desc_set) = self.get_or_alloc_desc_set(
                            slot_idx,
                            ubo_buf,
                            self.dummy_tex.view,
                            self.dummy_tex.view,
                            self.dummy_tex.view,
                            self.samplers[1],
                        ) else {
                            continue;
                        };
                        let Some(sc) = clamp_vk_scissor(scissor, active_fb_w, active_fb_h) else {
                            continue;
                        };
                        (self.dev_fns.cmd_bind_pipeline)(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
                        (self.dev_fns.cmd_set_scissor)(cmd, 0, 1, &sc);
                        (self.dev_fns.cmd_bind_descriptor_sets)(
                            cmd,
                            VK_PIPELINE_BIND_POINT_GRAPHICS,
                            self.pipeline_layout,
                            0,
                            1,
                            &desc_set,
                            1,
                            &dyn_off,
                        );
                        (self.dev_fns.cmd_bind_vertex_buffers)(cmd, 0, 1, &vb, &vb_off);
                        (self.dev_fns.cmd_draw)(cmd, 4, pt_count as u32, 0, 0);
                    }
                }
            }

            // End any open render pass before final resolve / SSAA downsample.
            end_rp(self, &mut in_render_pass);

            let ext_layout = target.external_layout;
            let out_w = width.max(1);
            let out_h = height.max(1);

            if target.effective_samples > 1 && target.msaa_img.is_some() {
                // Ensure fresh msaa_img (e.g. empty ops) never resolves uninitialized VRAM.
                if target
                    .msaa_img
                    .as_ref()
                    .is_some_and(|m| m.layout == VK_IMAGE_LAYOUT_UNDEFINED)
                    && !self.clear_fresh_msaa_target(cmd, target)
                {
                    let _ = (self.dev_fns.end_command_buffer)(cmd);
                    restore_layouts(self, target);
                    return false;
                }
                let msaa = target.msaa_img.as_mut().unwrap();
                let m_img = msaa.image;
                let m_prev = msaa.layout;
                self.cmd_transition_image(
                    cmd,
                    m_img,
                    VK_IMAGE_ASPECT_COLOR_BIT,
                    1,
                    m_prev,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                );
                self.cmd_transition_image(
                    cmd,
                    target.resolve_img.image,
                    VK_IMAGE_ASPECT_COLOR_BIT,
                    1,
                    target.resolve_img.layout,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                );
                let res_region = VkImageResolve {
                    srcSubresource: VkImageSubresourceLayers {
                        aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                        mipLevel: 0,
                        baseArrayLayer: 0,
                        layerCount: 1,
                    },
                    srcOffset: VkOffset3D { x: 0, y: 0, z: 0 },
                    dstSubresource: VkImageSubresourceLayers {
                        aspectMask: VK_IMAGE_ASPECT_COLOR_BIT,
                        mipLevel: 0,
                        baseArrayLayer: 0,
                        layerCount: 1,
                    },
                    dstOffset: VkOffset3D { x: 0, y: 0, z: 0 },
                    extent: VkExtent3D {
                        width: out_w.min(target.capacity_width),
                        height: out_h.min(target.capacity_height),
                        depth: 1,
                    },
                };
                (self.dev_fns.cmd_resolve_image)(
                    cmd,
                    m_img,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    target.resolve_img.image,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    1,
                    &res_region,
                );
                self.cmd_transition_image(
                    cmd,
                    m_img,
                    VK_IMAGE_ASPECT_COLOR_BIT,
                    1,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                );
                msaa.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                self.cmd_transition_image(
                    cmd,
                    target.resolve_img.image,
                    VK_IMAGE_ASPECT_COLOR_BIT,
                    1,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    ext_layout,
                );
                target.resolve_img.layout = ext_layout;
            } else if scale == 2 && target.ssaa_img.is_some() && target.resolve_no_ds_fb != 0 {
                // Ensure fresh ssaa_img (e.g. empty ops) never downsamples uninitialized VRAM.
                if let Some(ssaa) = target.ssaa_img.as_mut() {
                    if ssaa.layout == VK_IMAGE_LAYOUT_UNDEFINED {
                        self.ensure_color_attachment_ready(cmd, ssaa);
                    }
                }
                let (ssaa_img_h, ssaa_view, ssaa_w, ssaa_h, ssaa_prev) = {
                    let s = target.ssaa_img.as_ref().unwrap();
                    (s.image, s.view, s.width, s.height, s.layout)
                };
                self.cmd_transition_image(
                    cmd,
                    ssaa_img_h,
                    VK_IMAGE_ASPECT_COLOR_BIT,
                    1,
                    ssaa_prev,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                );
                target.ssaa_img.as_mut().unwrap().layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

                self.ensure_color_attachment_ready(cmd, &mut target.resolve_img);

                if let (Some(rp), Some(pipe)) = (
                    self.render_pass_for(RenderPassKey {
                        samples: 1,
                        has_stencil: false,
                    }),
                    self.pipeline_for(PsoKey {
                        program: 4,
                        samples: 1,
                        has_stencil: false,
                        blend: 0,
                        cull: 0,
                        stencil: 0,
                        color_write: true,
                    }),
                ) {
                    let rp_bi = VkRenderPassBeginInfo {
                        sType: VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
                        pNext: ptr::null(),
                        renderPass: rp,
                        framebuffer: target.resolve_no_ds_fb,
                        renderArea: VkRect2D {
                            offset: VkOffset2D { x: 0, y: 0 },
                            extent: VkExtent2D {
                                width: out_w.min(target.capacity_width),
                                height: out_h.min(target.capacity_height),
                            },
                        },
                        clearValueCount: 0,
                        pClearValues: ptr::null(),
                    };
                    (self.dev_fns.cmd_begin_render_pass)(cmd, &rp_bi, VK_SUBPASS_CONTENTS_INLINE);
                    let vp = VkViewport {
                        x: 0.0,
                        y: 0.0,
                        width: out_w as f32,
                        height: out_h as f32,
                        minDepth: 0.0,
                        maxDepth: 1.0,
                    };
                    let sc = VkRect2D {
                        offset: VkOffset2D { x: 0, y: 0 },
                        extent: VkExtent2D {
                            width: out_w,
                            height: out_h,
                        },
                    };
                    (self.dev_fns.cmd_set_viewport)(cmd, 0, 1, &vp);
                    (self.dev_fns.cmd_set_scissor)(cmd, 0, 1, &sc);

                    let uni = ShaderUniforms {
                        v0: [1.0 / (ssaa_w as f32), 1.0 / (ssaa_h as f32), 0.0, 0.0],
                        v1: [0.0; 4],
                        v2: [0.0; 4],
                        v3: [0.0; 4],
                        v4: [0.0; 4],
                        i5: [0; 4],
                        v6: [0.0; 4],
                        v7: [0.0; 4],
                        v8: [0.0; 4],
                    };
                    if let Some((ubo_buf, dyn_off)) = self.stage_uniform(slot_idx, &uni) {
                        if let Some(desc_set) = self.get_or_alloc_desc_set(
                            slot_idx,
                            ubo_buf,
                            ssaa_view,
                            self.dummy_tex.view,
                            self.dummy_tex.view,
                            self.samplers[1],
                        ) {
                            (self.dev_fns.cmd_bind_pipeline)(
                                cmd,
                                VK_PIPELINE_BIND_POINT_GRAPHICS,
                                pipe,
                            );
                            (self.dev_fns.cmd_bind_descriptor_sets)(
                                cmd,
                                VK_PIPELINE_BIND_POINT_GRAPHICS,
                                self.pipeline_layout,
                                0,
                                1,
                                &desc_set,
                                1,
                                &dyn_off,
                            );
                            (self.dev_fns.cmd_draw)(cmd, 3, 1, 0, 0);
                        }
                    }
                    (self.dev_fns.cmd_end_render_pass)(cmd);
                }

                self.cmd_transition_image(
                    cmd,
                    ssaa_img_h,
                    VK_IMAGE_ASPECT_COLOR_BIT,
                    1,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                );
                target.ssaa_img.as_mut().unwrap().layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
                self.cmd_transition_image(
                    cmd,
                    target.resolve_img.image,
                    VK_IMAGE_ASPECT_COLOR_BIT,
                    1,
                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    ext_layout,
                );
                target.resolve_img.layout = ext_layout;
            } else {
                // Ensure fresh resolve_img (e.g. empty ops) is initialized before external handoff.
                if target.resolve_img.layout == VK_IMAGE_LAYOUT_UNDEFINED {
                    self.ensure_color_attachment_ready(cmd, &mut target.resolve_img);
                }
                self.transition_alloc(cmd, &mut target.resolve_img, VK_IMAGE_ASPECT_COLOR_BIT, ext_layout);
            }

            let er = (self.dev_fns.end_command_buffer)(cmd);
            if !self.check_vk(er) {
                restore_layouts(self, target);
                return false;
            }
            let si = VkSubmitInfo {
                sType: VK_STRUCTURE_TYPE_SUBMIT_INFO,
                pNext: ptr::null(),
                waitSemaphoreCount: 0,
                pWaitSemaphores: ptr::null(),
                pWaitDstStageMask: ptr::null(),
                commandBufferCount: 1,
                pCommandBuffers: &cmd,
                signalSemaphoreCount: 0,
                pSignalSemaphores: ptr::null(),
            };
            let sr = (self.dev_fns.queue_submit)(self.queue, 1, &si, fence);
            if !self.check_vk(sr) {
                restore_layouts(self, target);
                return false;
            }
            self.frames[slot_idx].submitted = true;
            self.frames[slot_idx].submit_seq = upcoming_seq;
            self.next_seq += 1;
            true
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::gpu::driver_turn::DriverTurn;
    use crate::gpu::{
        software::SoftwareBackend, GpuEngine, CMD_BEGIN_GROUP, CMD_DRAW_LEAF, CMD_END_GROUP,
        CMD_FILL_BATCH, CMD_LINE_BATCH, CMD_POINT_BATCH, CMD_POLYLINE_BATCH, CMD_TEXTURE_QUAD,
        FILTER_BILINEAR, GROUP_FLAG_INVERT_MASK, LEAF_FLAG_HAS_TINT, LEAF_FLAG_INVERT_MASK,
        PIXEL_RGBA8_PREMUL, PIXEL_RGBA8_STRAIGHT, QUAD_FLAG_NEAREST_MAG,
    };

    fn push_leaf(
        words: &mut Vec<u32>,
        mesh_id: u32,
        texture_id: u32,
        blend_mode: u32,
        alpha_mode: u32,
        opacity: f32,
        masks: &[(u32, u32)],
    ) {
        words.push(CMD_DRAW_LEAF);
        words.push(mesh_id);
        words.push(texture_id);
        words.push(blend_mode);
        words.push(alpha_mode);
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
    fn vulkan_hardware_masks_groups_blends_lines_points_msaa_ssaa_and_software_parity() {
        let _turn = DriverTurn::take();
        let Ok(backend) = VulkanBackend::new(None) else {
            // Gracefully skip only if no Vulkan ICD is installed on the host.
            return;
        };
        assert_eq!(backend.backend_kind(), BACKEND_VULKAN);
        assert!(!backend.adapter_name_cstr().to_bytes().is_empty());

        let mut vk = GpuEngine::new(backend);
        let mut sw = GpuEngine::new(SoftwareBackend::new());

        // 16x16 opaque red, mipmapped blue, and asymmetric top-left half-mask.
        let mut red = vec![0u8; 16 * 16 * 4];
        let mut blue = vec![0u8; 16 * 16 * 4];
        let mut mask = vec![0u8; 16 * 16 * 4];
        for y in 0..16usize {
            for x in 0..16usize {
                let i = (y * 16 + x) * 4;
                red[i..i + 4].copy_from_slice(&[220, 40, 60, 255]);
                blue[i..i + 4].copy_from_slice(&[40, 120, 240, 255]);
                // Left half opaque, right half transparent (verifies horizontal & vertical orientation too)
                let a = if x < 8 && y < 12 { 255 } else { 0 };
                mask[i..i + 4].copy_from_slice(&[255, 255, 255, a]);
            }
        }

        let vk_red = vk
            .upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR)
            .unwrap();
        let vk_blue = vk
            .upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR)
            .unwrap();
        let vk_mask = vk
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

        // Exercise incremental sub-rect update_texture
        let patch = [220u8, 40, 60, 255].repeat(16);
        assert!(vk.update_texture(vk_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
        assert!(sw.update_texture(sw_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
        assert!(vk.backend.set_texture_filtering(vk_blue, FILTER_ANISO_4X));

        let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
        let idx = [0u32, 2, 1, 1, 2, 3];
        let full_pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
        assert!(vk.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
        assert!(vk.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));
        assert!(sw.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
        assert!(sw.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));

        let mut vk_tgt = vk.backend.create_target().unwrap();
        let mut sw_tgt = sw.backend.create_target().unwrap();

        // Test 1x, 4x MSAA, 2x SSAA, and dynamic resize across multiple frames
        let configs = [
            (64u32, 64u32, 0u32, 1u32),
            (64, 64, 4, 1),
            (64, 64, 0, 2),
            (96, 80, 0, 1),
        ];

        for (ci, &(w, h, samples, scale)) in configs.iter().enumerate() {
            let moving_pos = [8.0f32, 8.0, 48.0, 8.0, 8.0, 48.0, 48.0, 48.0];
            assert!(vk.sync_mesh(2, Some(&moving_pos), None, None));
            assert!(sw.sync_mesh(2, Some(&moving_pos), None, None));

            let info = vk
                .backend
                .ensure_target(&mut vk_tgt, w, h, samples, scale)
                .expect("ensure_target failed");
            assert_ne!(info.native_texture, 0);
            let _ = sw
                .backend
                .ensure_target(&mut sw_tgt, w, h, 0, info.effective_scale);

            let build_cmds = |t_red: u32, t_blue: u32, t_mask: u32| -> Vec<u32> {
                let mut cmds = Vec::new();
                push_leaf(&mut cmds, 1, t_red, 0, 0, 1.0, &[]);
                // Isolated group with Screen blend (10) & Over (0), masked by t_mask
                cmds.push(CMD_BEGIN_GROUP);
                cmds.push(10); // Screen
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
                // Line batch at y = 56
                cmds.push(CMD_LINE_BATCH);
                cmds.push(0xFFFF_FFFF);
                cmds.push(3.0f32.to_bits());
                cmds.push(1);
                for f in [4.0f32, 56.0, 60.0, 56.0] {
                    cmds.push(f.to_bits());
                }
                // Point batch at (52, 16)
                cmds.push(CMD_POINT_BATCH);
                cmds.push(0xFF_00_FF_00);
                cmds.push(0xFF_00_00_FF);
                cmds.push(6.0f32.to_bits());
                cmds.push(2.0f32.to_bits());
                cmds.push(1);
                cmds.push(52.0f32.to_bits());
                cmds.push(16.0f32.to_bits());
                cmds
            };

            let vk_cmds = build_cmds(vk_red, vk_blue, vk_mask);
            let sw_cmds = build_cmds(sw_red, sw_blue, sw_mask);

            assert!(vk.draw_canvas_scene(
                &mut vk_tgt,
                info.effective_scale,
                w,
                h,
                [1.0, 0.0, 1.0, 0.0],
                &vk_cmds,
            ));
            assert!(sw.draw_canvas_scene(
                &mut sw_tgt,
                info.effective_scale,
                w,
                h,
                [1.0, 0.0, 1.0, 0.0],
                &sw_cmds,
            ));

            let mut vk_px = vec![0u8; (w * h * 4) as usize];
            let mut sw_px = vec![0u8; (w * h * 4) as usize];
            assert!(vk.backend.read_target_pixels(&mut vk_tgt, w, h, &mut vk_px));
            assert!(sw.backend.read_target_pixels(&mut sw_tgt, w, h, &mut sw_px));

            // Sample points:
            // (20, 20): inside masked Screen-blended group
            // (44, 20): outside mask horizontally -> pure red backdrop
            // (20, 56): on the white horizontal line
            // (52, 16): center of green-filled point disc
            // (2, 2): pure red backdrop corner
            for &(px, py) in &[(20usize, 20usize), (44, 20), (20, 56), (52, 16), (2, 2)] {
                let off = (py * (w as usize) + px) * 4;
                for c in 0..4 {
                    let diff = (vk_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                    assert!(
                        diff <= 3,
                        "config {ci} ({w}x{h} s={samples} sc={scale}) pixel ({px},{py}) ch {c} mismatch: vk={:?} sw={:?}",
                        &vk_px[off..off + 4],
                        &sw_px[off..off + 4],
                    );
                }
            }
        }

        // Test even-odd FillBatch stencil + clipped TextureQuad
        let green_patch = [0u8, 255, 0, 255].repeat(4);
        let paint_vk = vk
            .upload_texture(None, 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_BILINEAR)
            .unwrap();
        assert!(vk.update_texture(paint_vk, 0, 0, 2, 2, &green_patch, PIXEL_RGBA8_PREMUL));

        let info = vk.backend.ensure_target(&mut vk_tgt, 32, 32, 0, 1).unwrap();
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
        overlay_cmds.extend_from_slice(&[CMD_TEXTURE_QUAD, paint_vk, QUAD_FLAG_NEAREST_MAG]);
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
        assert!(vk.draw_canvas_scene(
            &mut vk_tgt,
            info.effective_scale,
            32,
            32,
            [1.0, 0.0, 1.0, 0.0],
            &overlay_cmds,
        ));
        let mut px = vec![0u8; 32 * 32 * 4];
        assert!(vk.backend.read_target_pixels(&mut vk_tgt, 32, 32, &mut px));
        let ring = (6 * 32 + 6) * 4;
        assert_eq!(&px[ring..ring + 4], &[255, 0, 0, 255]);
        let hole = (19 * 32 + 19) * 4;
        assert_eq!(&px[hole..hole + 4], &[0, 0, 0, 0]);
        let clip = (13 * 32 + 13) * 4;
        assert_eq!(&px[clip..clip + 4], &[0, 255, 0, 255]);

        // Test borrowing host-owned VkInstance/VkPhysicalDevice/VkDevice/VkQueue via VulkanInit
        let init = VulkanInit {
            struct_size: std::mem::size_of::<VulkanInit>() as u32,
            graphics_queue_family: vk.backend.queue_family,
            instance: vk.backend.instance as usize as u64,
            physical_device: vk.backend.physical_device as usize as u64,
            device: vk.backend.device as usize as u64,
            graphics_queue: vk.backend.queue as usize as u64,
            get_instance_proc_addr: vk.backend.inst_fns.get_instance_proc_addr as *const c_void,
        };
        {
            let mut borrowed = VulkanBackend::new(Some(&init))
                .expect("VulkanBackend::new(Some(&init)) borrow mode must succeed");
            assert!(!borrowed.owns_device);
            assert!(!borrowed.owns_instance);
            let mut bt = borrowed.create_target().unwrap();
            let binfo = borrowed.ensure_target(&mut bt, 16, 16, 0, 1).unwrap();
            assert_ne!(binfo.native_texture, 0);
            borrowed.destroy_target(bt);
            // Dropping `borrowed` must NOT destroy the host's VkDevice/VkInstance.
        }

        // Host backend must still work cleanly after borrowed backend dropped!
        assert!(vk.draw_canvas_scene(
            &mut vk_tgt,
            info.effective_scale,
            32,
            32,
            [1.0, 0.0, 1.0, 0.0],
            &overlay_cmds,
        ));

        vk.backend.destroy_target(vk_tgt);
        sw.backend.destroy_target(sw_tgt);
    }

    #[test]
    fn vulkan_hardware_blends_culling_dynamic_surface_and_multiframe_msaa_composite_parity() {
        let _turn = DriverTurn::take();
        let Ok(backend) = VulkanBackend::new(None) else {
            return;
        };
        let mut vk = GpuEngine::new(backend);
        let mut sw = GpuEngine::new(SoftwareBackend::new());

        // 8x8 base/source/gradient textures
        let mut base_px = vec![0u8; 8 * 8 * 4];
        let mut src_px = vec![0u8; 8 * 8 * 4];
        let mut grad_px = vec![0u8; 8 * 8 * 4];
        for y in 0..8usize {
            for x in 0..8usize {
                let i = (y * 8 + x) * 4;
                base_px[i..i + 4].copy_from_slice(&[180, 90, 60, 220]);
                src_px[i..i + 4].copy_from_slice(&[70, 170, 210, 200]);
                grad_px[i..i + 4].copy_from_slice(&[
                    (x * 32) as u8,
                    (y * 32) as u8,
                    200,
                    255,
                ]);
            }
        }
        let vk_base = vk
            .upload_texture(Some(&base_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let vk_src = vk
            .upload_texture(Some(&src_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let vk_grad = vk
            .upload_texture(Some(&grad_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR)
            .unwrap();
        let sw_base = sw
            .upload_texture(Some(&base_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let sw_src = sw
            .upload_texture(Some(&src_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let sw_grad = sw
            .upload_texture(Some(&grad_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR)
            .unwrap();

        // CCW quad in screen space (0,0)-(0,32)-(32,0) & (32,0)-(0,32)-(32,32)
        let pos = [0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0];
        let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
        let idx_ccw = [0u32, 2, 1, 1, 2, 3];
        let idx_cw = [0u32, 1, 2, 1, 3, 2];
        assert!(vk.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx_ccw)));
        assert!(vk.sync_mesh(2, Some(&pos), Some(&uvs), Some(&idx_cw)));
        assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx_ccw)));
        assert!(sw.sync_mesh(2, Some(&pos), Some(&uvs), Some(&idx_cw)));

        let mut vk_tgt = vk.backend.create_target().unwrap();
        let mut sw_tgt = sw.backend.create_target().unwrap();
        let _ = vk.backend.ensure_target(&mut vk_tgt, 32, 32, 0, 1).unwrap();
        let _ = sw.backend.ensure_target(&mut sw_tgt, 32, 32, 0, 1).unwrap();

        // 1. Test representative W3C/Cubism color modes + Porter-Duff/conjoint/disjoint alpha modes.
        let blend_cases: &[(u32, u32)] = &[
            (0, 0),
            (1, 0), // CubismAdd
            (2, 0), // CubismMultiply
            (3, 0), // Add
            (5, 0), // Darken
            (6, 0), // Multiply
            (7, 0), // ColorBurn
            (9, 0), // Lighten
            (10, 0), // Screen
            (11, 0), // ColorDodge
            (12, 0), // Overlay
            (13, 0), // SoftLight
            (14, 0), // HardLight
            (15, 0), // LinearLight
            (16, 0), // Color
            (17, 0), // Luminosity
            (0, 1), // SourceIn
            (0, 2), // SourceOut
            (10, 3), // Screen + Conjoint
            (6, 4), // Multiply + Disjoint
        ];
        for &(cm, am) in blend_cases {
            let mut vk_cmds = Vec::new();
            let mut sw_cmds = Vec::new();
            push_leaf(&mut vk_cmds, 1, vk_base, 0, 0, 1.0, &[]);
            push_leaf(&mut vk_cmds, 1, vk_src, cm, am, 0.8, &[]);
            push_leaf(&mut sw_cmds, 1, sw_base, 0, 0, 1.0, &[]);
            push_leaf(&mut sw_cmds, 1, sw_src, cm, am, 0.8, &[]);
            assert!(vk.draw_canvas_scene(&mut vk_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &vk_cmds));
            assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &sw_cmds));

            let mut vk_px = vec![0u8; 32 * 32 * 4];
            let mut sw_px = vec![0u8; 32 * 32 * 4];
            assert!(vk.backend.read_target_pixels(&mut vk_tgt, 32, 32, &mut vk_px));
            assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));
            let off = (16 * 32 + 16) * 4;
            for c in 0..4 {
                let diff = (vk_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                assert!(
                    diff <= 3,
                    "blend ({cm},{am}) ch {c} mismatch: vk={:?} sw={:?}",
                    &vk_px[off..off + 4],
                    &sw_px[off..off + 4],
                );
            }
        }

        // 2. Test backface culling parity (both normal sy=+1 and flipped sy=-1).
        for &(tr, mesh_id) in &[
            ([1.0f32, 0.0, 1.0, 0.0], 1u32),
            ([1.0, 0.0, 1.0, 0.0], 2),
            ([1.0, 0.0, -1.0, 32.0], 1),
            ([1.0, 0.0, -1.0, 32.0], 2),
        ] {
            let build_cull = |tid: u32| -> Vec<u32> {
                let mut w = Vec::new();
                w.extend_from_slice(&[CMD_DRAW_LEAF, mesh_id, tid, 0, 0, crate::gpu::LEAF_FLAG_CULL_BACKFACES]);
                w.push(1.0f32.to_bits());
                w.extend_from_slice(&[1.0f32.to_bits(); 3]);
                w.extend_from_slice(&[0.0f32.to_bits(); 3]);
                w.push(0);
                w
            };
            assert!(vk.draw_canvas_scene(&mut vk_tgt, 1, 32, 32, tr, &build_cull(vk_base)));
            assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 32, 32, tr, &build_cull(sw_base)));
            let mut vk_px = vec![0u8; 32 * 32 * 4];
            let mut sw_px = vec![0u8; 32 * 32 * 4];
            assert!(vk.backend.read_target_pixels(&mut vk_tgt, 32, 32, &mut vk_px));
            assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));
            let off = (16 * 32 + 16) * 4;
            assert_eq!(
                &vk_px[off..off + 4],
                &sw_px[off..off + 4],
                "cull parity mismatch for mesh {mesh_id} tr={tr:?}"
            );
        }

        // 3. Test DynamicSurface homography + flip_y directly via LowOp.
        for flip_y in [false, true] {
            let scratch = FrameScratch::default();
            let inv_h = [1.0 / 32.0, 0.0, 0.0, 0.0, 1.0 / 32.0, 0.0, 0.0, 0.0, 1.0];
            let build_ops = |base_tid: u32, surf_tid: u32| -> Vec<LowOp> {
                vec![
                    LowOp::BeginPass {
                        pass: PassTarget::Root,
                        clear_color: Some([0, 0, 32, 32]),
                        clear_stencil: true,
                    },
                    LowOp::DrawTriangles {
                        source: TriSource::CachedMesh(1),
                        transform: [1.0, 0.0, 1.0, 0.0],
                        texture_id: base_tid,
                        shader: MeshShaderMode::DynamicSurface {
                            surface_tex: surf_tid as u64,
                            homography_inv: inv_h,
                            flip_y,
                        },
                        blend: HwBlend::SourceOver,
                        multiply: [1.0; 3],
                        screen: [0.0; 3],
                        opacity: 1.0,
                        mask: MaskSampling::None,
                        cull: CullMode::None,
                        nearest_mag: false,
                        stencil: StencilMode::Disabled,
                        color_write: true,
                        scissor: [0, 0, 32, 32],
                    },
                ]
            };
            assert!(vk.backend.execute_frame(&mut vk_tgt, 32, 32, &scratch, &build_ops(vk_base, vk_grad)));
            assert!(sw.backend.execute_frame(&mut sw_tgt, 32, 32, &scratch, &build_ops(sw_base, sw_grad)));
            let mut vk_px = vec![0u8; 32 * 32 * 4];
            let mut sw_px = vec![0u8; 32 * 32 * 4];
            assert!(vk.backend.read_target_pixels(&mut vk_tgt, 32, 32, &mut vk_px));
            assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));
            for &(px, py) in &[(4usize, 4usize), (26, 26), (4, 26)] {
                let off = (py * 32 + px) * 4;
                for c in 0..4 {
                    let diff = (vk_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                    assert!(
                        diff <= 4,
                        "DynamicSurface flip_y={flip_y} ({px},{py}) ch {c} mismatch: vk={:?} sw={:?}",
                        &vk_px[off..off + 4],
                        &sw_px[off..off + 4],
                    );
                }
            }
        }

        // 4. Multi-frame non-64-aligned MSAA CompositeLayer stress (190x150 -> 113x97, 36 frames).
        let big_pos = [-10.0f32, -10.0, 220.0, -10.0, -10.0, 220.0, 220.0, 220.0];
        assert!(vk.sync_mesh(3, Some(&big_pos), Some(&uvs), Some(&idx_ccw)));
        assert!(sw.sync_mesh(3, Some(&big_pos), Some(&uvs), Some(&idx_ccw)));
        let mut vk_large = vk.backend.create_target().unwrap();
        let mut vk_small = vk.backend.create_target().unwrap();
        let mut sw_small = sw.backend.create_target().unwrap();
        let _ = vk.backend.ensure_target(&mut vk_large, 190, 150, 4, 1).unwrap();
        let info_s = vk.backend.ensure_target(&mut vk_small, 113, 97, 4, 1).unwrap();
        let _ = sw.backend.ensure_target(&mut sw_small, 113, 97, 0, info_s.effective_scale).unwrap();

        let build_msaa_cmds = |t_base: u32, t_src: u32| -> Vec<u32> {
            let mut c = Vec::new();
            push_leaf(&mut c, 3, t_base, 0, 0, 1.0, &[]);
            c.push(CMD_BEGIN_GROUP);
            c.push(10); // Screen
            c.push(0);
            c.push(0);
            c.push(0.75f32.to_bits());
            c.extend_from_slice(&[1.0f32.to_bits(); 3]);
            c.extend_from_slice(&[0.0f32.to_bits(); 3]);
            c.push(0);
            push_leaf(&mut c, 3, t_src, 0, 0, 1.0, &[]);
            c.push(CMD_END_GROUP);
            c
        };
        let vk_mcmds = build_msaa_cmds(vk_base, vk_src);
        let sw_mcmds = build_msaa_cmds(sw_base, sw_src);
        assert!(vk.draw_canvas_scene(&mut vk_large, 1, 190, 150, [1.0, 0.0, 1.0, 0.0], &vk_mcmds));
        for _ in 0..36 {
            assert!(vk.draw_canvas_scene(&mut vk_small, 1, 113, 97, [1.0, 0.0, 1.0, 0.0], &vk_mcmds));
        }
        assert!(sw.draw_canvas_scene(&mut sw_small, 1, 113, 97, [1.0, 0.0, 1.0, 0.0], &sw_mcmds));
        let mut vk_px = vec![0u8; 113 * 97 * 4];
        let mut sw_px = vec![0u8; 113 * 97 * 4];
        assert!(vk.backend.read_target_pixels(&mut vk_small, 113, 97, &mut vk_px));
        assert!(sw.backend.read_target_pixels(&mut sw_small, 113, 97, &mut sw_px));
        let off = (48 * 113 + 56) * 4;
        for c in 0..4 {
            let diff = (vk_px[off + c] as i32 - sw_px[off + c] as i32).abs();
            assert!(
                diff <= 3,
                "MSAA CompositeLayer 113x97 ch {c} mismatch: vk={:?} sw={:?}",
                &vk_px[off..off + 4],
                &sw_px[off..off + 4],
            );
        }

        vk.backend.destroy_target(vk_large);
        vk.backend.destroy_target(vk_small);
        sw.backend.destroy_target(sw_small);
        vk.backend.destroy_target(vk_tgt);
        sw.backend.destroy_target(sw_tgt);
    }

    #[test]
    fn vulkan_init_validation_rejects_bad_struct_size_and_partial_handles() {
        let too_small = VulkanInit {
            struct_size: 4,
            graphics_queue_family: 0,
            instance: 0,
            physical_device: 0,
            device: 0,
            graphics_queue: 0,
            get_instance_proc_addr: ptr::null(),
        };
        assert!(VulkanBackend::new(Some(&too_small)).is_err());

        // Partial borrow handles must return Err instead of silently falling back to standalone.
        let partials = [
            VulkanInit {
                struct_size: std::mem::size_of::<VulkanInit>() as u32,
                graphics_queue_family: 0,
                instance: 1,
                physical_device: 0,
                device: 0,
                graphics_queue: 0,
                get_instance_proc_addr: ptr::null(),
            },
            VulkanInit {
                struct_size: std::mem::size_of::<VulkanInit>() as u32,
                graphics_queue_family: 0,
                instance: 0,
                physical_device: 1,
                device: 2,
                graphics_queue: 3,
                get_instance_proc_addr: ptr::null(),
            },
            VulkanInit {
                struct_size: std::mem::size_of::<VulkanInit>() as u32,
                graphics_queue_family: 0,
                instance: 1,
                physical_device: 2,
                device: 3,
                graphics_queue: 0,
                get_instance_proc_addr: ptr::null(),
            },
        ];
        for init in &partials {
            assert!(
                VulkanBackend::new(Some(init)).is_err(),
                "Partial VulkanInit handles must fail: {init:?}"
            );
        }
    }

    #[test]
    fn vulkan_hardware_inverted_masks_polyline_nested_groups_and_tint_parity() {
        let _turn = DriverTurn::take();
        let Ok(backend) = VulkanBackend::new(None) else {
            return;
        };
        let mut vk = GpuEngine::new(backend);
        let mut sw = GpuEngine::new(SoftwareBackend::new());

        // Solid red, green, blue, and left-half mask (x < 8 opaque, x >= 8 transparent).
        let mut red = vec![0u8; 16 * 16 * 4];
        let mut green = vec![0u8; 16 * 16 * 4];
        let mut blue = vec![0u8; 16 * 16 * 4];
        let mut mask = vec![0u8; 16 * 16 * 4];
        for y in 0..16usize {
            for x in 0..16usize {
                let i = (y * 16 + x) * 4;
                red[i..i + 4].copy_from_slice(&[200, 40, 40, 255]);
                green[i..i + 4].copy_from_slice(&[40, 200, 60, 220]);
                blue[i..i + 4].copy_from_slice(&[40, 80, 220, 200]);
                let a = if x < 8 { 255 } else { 0 };
                mask[i..i + 4].copy_from_slice(&[255, 255, 255, a]);
            }
        }
        let vk_red = vk.upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
        let vk_green = vk.upload_texture(Some(&green), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
        let vk_blue = vk.upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
        let vk_mask = vk.upload_texture(Some(&mask), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();

        let sw_red = sw.upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
        let sw_green = sw.upload_texture(Some(&green), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
        let sw_blue = sw.upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
        let sw_mask = sw.upload_texture(Some(&mask), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();

        let full_pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
        let inner_pos = [8.0f32, 8.0, 56.0, 8.0, 8.0, 56.0, 56.0, 56.0];
        let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
        let idx = [0u32, 2, 1, 1, 2, 3];
        assert!(vk.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
        assert!(vk.sync_mesh(2, Some(&inner_pos), Some(&uvs), Some(&idx)));
        assert!(sw.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
        assert!(sw.sync_mesh(2, Some(&inner_pos), Some(&uvs), Some(&idx)));

        let mut vk_tgt = vk.backend.create_target().unwrap();
        let mut sw_tgt = sw.backend.create_target().unwrap();
        let _ = vk.backend.ensure_target(&mut vk_tgt, 64, 64, 0, 1).unwrap();
        let _ = sw.backend.ensure_target(&mut sw_tgt, 64, 64, 0, 1).unwrap();

        // 1. Inverted masks (LEAF_FLAG_INVERT_MASK & GROUP_FLAG_INVERT_MASK) + LEAF_FLAG_HAS_TINT
        let build_inv_and_tint = |t_r: u32, t_g: u32, t_b: u32, t_m: u32| -> Vec<u32> {
            let mut c = Vec::new();
            // Base red quad with tint wash (LEAF_FLAG_HAS_TINT)
            c.extend_from_slice(&[CMD_DRAW_LEAF, 1, t_r, 0, 0, LEAF_FLAG_HAS_TINT]);
            c.push(1.0f32.to_bits());
            c.extend_from_slice(&[1.0f32.to_bits(); 3]);
            c.extend_from_slice(&[0.0f32.to_bits(); 3]);
            // Premultiplied tint wash RGBA
            for f in [0.1f32, 0.2, 0.3, 0.35] {
                c.push(f.to_bits());
            }
            c.push(0); // no masks

            // Leaf with LEAF_FLAG_INVERT_MASK: drawn ONLY on right half (x >= 32)
            c.extend_from_slice(&[CMD_DRAW_LEAF, 1, t_g, 0, 0, LEAF_FLAG_INVERT_MASK]);
            c.push(0.8f32.to_bits());
            c.extend_from_slice(&[1.0f32.to_bits(); 3]);
            c.extend_from_slice(&[0.0f32.to_bits(); 3]);
            c.push(1);
            c.push(1);
            c.push(t_m);

            // Isolated group with GROUP_FLAG_INVERT_MASK + Screen blend (10): drawn ONLY on right half
            c.extend_from_slice(&[CMD_BEGIN_GROUP, 10, 0, GROUP_FLAG_INVERT_MASK]);
            c.push(0.75f32.to_bits());
            c.extend_from_slice(&[1.0f32.to_bits(); 3]);
            c.extend_from_slice(&[0.0f32.to_bits(); 3]);
            c.push(1);
            c.push(1);
            c.push(t_m);
            push_leaf(&mut c, 2, t_b, 0, 0, 1.0, &[]);
            c.push(CMD_END_GROUP);
            c
        };
        assert!(vk.draw_canvas_scene(&mut vk_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &build_inv_and_tint(vk_red, vk_green, vk_blue, vk_mask)));
        assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &build_inv_and_tint(sw_red, sw_green, sw_blue, sw_mask)));

        let mut vk_px = vec![0u8; 64 * 64 * 4];
        let mut sw_px = vec![0u8; 64 * 64 * 4];
        assert!(vk.backend.read_target_pixels(&mut vk_tgt, 64, 64, &mut vk_px));
        assert!(sw.backend.read_target_pixels(&mut sw_tgt, 64, 64, &mut sw_px));

        // Left half (16, 32): masked out -> tinted red only; Right half (48, 32): green + blue screen group
        let left_off = (32 * 64 + 16) * 4;
        let right_off = (32 * 64 + 48) * 4;
        assert_ne!(&vk_px[left_off..left_off + 4], &vk_px[right_off..right_off + 4]);
        for &(px, py) in &[(16usize, 32usize), (48, 32), (4, 4), (60, 4)] {
            let off = (py * 64 + px) * 4;
            for ch in 0..4 {
                let diff = (vk_px[off + ch] as i32 - sw_px[off + ch] as i32).abs();
                assert!(
                    diff <= 3,
                    "inv-mask/tint pixel ({px},{py}) ch {ch} mismatch: vk={:?} sw={:?}",
                    &vk_px[off..off + 4],
                    &sw_px[off..off + 4],
                );
            }
        }

        // 2. Nested isolated groups: PassTarget::Layer(1) -> PassTarget::Layer(0) -> Root
        let build_nested = |t_r: u32, t_g: u32, t_b: u32| -> Vec<u32> {
            let mut c = Vec::new();
            push_leaf(&mut c, 1, t_r, 0, 0, 1.0, &[]);
            // Outer group -> Layer(0), Screen blend (10)
            c.extend_from_slice(&[CMD_BEGIN_GROUP, 10, 0, 0]);
            c.push(0.9f32.to_bits());
            c.extend_from_slice(&[1.0f32.to_bits(); 3]);
            c.extend_from_slice(&[0.0f32.to_bits(); 3]);
            c.push(0);
            push_leaf(&mut c, 1, t_g, 0, 0, 0.7, &[]);
            // Inner group -> Layer(1), Multiply blend (6) composited into Layer(0)
            c.extend_from_slice(&[CMD_BEGIN_GROUP, 6, 0, 0]);
            c.push(0.8f32.to_bits());
            c.extend_from_slice(&[1.0f32.to_bits(); 3]);
            c.extend_from_slice(&[0.0f32.to_bits(); 3]);
            c.push(0);
            push_leaf(&mut c, 2, t_b, 0, 0, 1.0, &[]);
            c.push(CMD_END_GROUP);
            c.push(CMD_END_GROUP);
            c
        };
        assert!(vk.draw_canvas_scene(&mut vk_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &build_nested(vk_red, vk_green, vk_blue)));
        assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &build_nested(sw_red, sw_green, sw_blue)));
        assert!(vk.backend.read_target_pixels(&mut vk_tgt, 64, 64, &mut vk_px));
        assert!(sw.backend.read_target_pixels(&mut sw_tgt, 64, 64, &mut sw_px));
        assert!(vk.backend.layers.len() >= 2, "Nested isolated groups must allocate Layer(0) and Layer(1)");
        for &(px, py) in &[(4usize, 4usize), (32, 32), (50, 50)] {
            let off = (py * 64 + px) * 4;
            for ch in 0..4 {
                let diff = (vk_px[off + ch] as i32 - sw_px[off + ch] as i32).abs();
                assert!(
                    diff <= 3,
                    "nested group pixel ({px},{py}) ch {ch} mismatch: vk={:?} sw={:?}",
                    &vk_px[off..off + 4],
                    &sw_px[off..off + 4],
                );
            }
        }

        // 3. CMD_POLYLINE_BATCH (`once_stencil` prevents double-blending at joins/corners)
        let mut poly_cmds = vec![
            CMD_POLYLINE_BATCH,
            0x80_FF_FF_00, // 50% alpha yellow
            6.0f32.to_bits(),
            1, // closed
            4, // 4 vertices
        ];
        for f in [16.0f32, 16.0, 48.0, 16.0, 48.0, 48.0, 16.0, 48.0] {
            poly_cmds.push(f.to_bits());
        }
        assert!(vk.draw_canvas_scene(&mut vk_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &poly_cmds));
        assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &poly_cmds));
        assert!(vk.backend.read_target_pixels(&mut vk_tgt, 64, 64, &mut vk_px));
        assert!(sw.backend.read_target_pixels(&mut sw_tgt, 64, 64, &mut sw_px));
        // Corner vertex (16, 16) and edge midpoint (32, 16) must both have single-pass ~50% alpha (~128), not double-blended (~192)
        for &(px, py) in &[(16usize, 16usize), (32, 16), (48, 48), (32, 32)] {
            let off = (py * 64 + px) * 4;
            for ch in 0..4 {
                let diff = (vk_px[off + ch] as i32 - sw_px[off + ch] as i32).abs();
                assert!(
                    diff <= 4,
                    "polyline once_stencil pixel ({px},{py}) ch {ch} mismatch: vk={:?} sw={:?}",
                    &vk_px[off..off + 4],
                    &sw_px[off..off + 4],
                );
            }
        }
        let corner_alpha = vk_px[(16 * 64 + 16) * 4 + 3];
        assert!(
            (corner_alpha as i32 - 128).abs() <= 4,
            "polyline corner double-blended: alpha={corner_alpha}"
        );

        vk.backend.destroy_target(vk_tgt);
        sw.backend.destroy_target(sw_tgt);
    }

    #[test]
    fn vulkan_hardware_notify_target_state_partial_clear_empty_ops_and_bounds() {
        let _turn = DriverTurn::take();
        let Ok(mut backend) = VulkanBackend::new(None) else {
            return;
        };
        let mut tgt = backend.create_target().unwrap();
        let _ = backend.ensure_target(&mut tgt, 32, 32, 0, 1).unwrap();

        // Overflow checks in ensure_target and update_texture
        assert!(backend.ensure_target(&mut tgt, u32::MAX, 32, 0, 1).is_none());
        let white = [255u8; 4 * 4 * 4];
        let tex = backend
            .upload_texture(&[MipLevel { width: 4, height: 4, bgra_premul: &white }], FILTER_NEAREST)
            .unwrap();
        assert!(!backend.update_texture(tex, u32::MAX, 0, 2, 2, &white));
        assert!(!backend.update_texture(tex, 0, u32::MAX, 2, 2, &white));

        // 1. notify_target_state validation: reject illegal layouts (PREINITIALIZED=8, depth/stencil=3,4, bogus)
        backend.notify_target_state(&mut tgt, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        assert_eq!(tgt.external_layout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        assert_eq!(tgt.resolve_img.layout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        for illegal in [3u32, 4, 8, 9, 123456] {
            backend.notify_target_state(&mut tgt, illegal);
            assert_eq!(tgt.external_layout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            assert_eq!(tgt.resolve_img.layout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }

        // Valid PRESENT_SRC_KHR handoff
        backend.notify_target_state(&mut tgt, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
        assert_eq!(tgt.external_layout, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
        assert_eq!(tgt.resolve_img.layout, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);

        // UNDEFINED must set resolve_img.layout=UNDEFINED while keeping external_layout valid
        backend.notify_target_state(&mut tgt, VK_IMAGE_LAYOUT_UNDEFINED);
        assert_eq!(tgt.resolve_img.layout, VK_IMAGE_LAYOUT_UNDEFINED);
        assert_eq!(tgt.external_layout, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);

        // Execute empty ops on fresh/UNDEFINED target: must clear to transparent black and transition to external_layout
        let scratch = FrameScratch::default();
        assert!(backend.execute_frame(&mut tgt, 32, 32, &scratch, &[]));
        assert_eq!(tgt.resolve_img.layout, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
        let mut px = vec![0xAAu8; 32 * 32 * 4];
        assert!(backend.read_target_pixels(&mut tgt, 32, 32, &mut px));
        assert!(px.iter().all(|&b| b == 0), "empty ops on UNDEFINED target must read transparent black");

        // Partial sub-rect clear on fresh 4x MSAA target must initialize outside pixels to transparent black
        let mut msaa_tgt = backend.create_target().unwrap();
        let _ = backend.ensure_target(&mut msaa_tgt, 32, 32, 4, 1).unwrap();
        let ops = [LowOp::BeginPass {
            pass: PassTarget::Root,
            clear_color: Some([8, 8, 16, 16]),
            clear_stencil: true,
        }];
        assert!(backend.execute_frame(&mut msaa_tgt, 32, 32, &scratch, &ops));
        px.fill(0xAA);
        assert!(backend.read_target_pixels(&mut msaa_tgt, 32, 32, &mut px));
        assert!(px.iter().all(|&b| b == 0), "partial clear on fresh MSAA target must not expose uninitialized VRAM");

        // Empty ops on fresh 4x MSAA and 2x SSAA targets must not resolve/downsample garbage
        let mut msaa_empty = backend.create_target().unwrap();
        let _ = backend.ensure_target(&mut msaa_empty, 32, 32, 4, 1).unwrap();
        assert!(backend.execute_frame(&mut msaa_empty, 32, 32, &scratch, &[]));
        px.fill(0xAA);
        assert!(backend.read_target_pixels(&mut msaa_empty, 32, 32, &mut px));
        assert!(px.iter().all(|&b| b == 0), "empty ops on fresh MSAA target must read transparent black");

        let mut ssaa_empty = backend.create_target().unwrap();
        let _ = backend.ensure_target(&mut ssaa_empty, 32, 32, 0, 2).unwrap();
        assert!(backend.execute_frame(&mut ssaa_empty, 32, 32, &scratch, &[]));
        px.fill(0xAA);
        assert!(backend.read_target_pixels(&mut ssaa_empty, 32, 32, &mut px));
        assert!(px.iter().all(|&b| b == 0), "empty ops on fresh SSAA target must read transparent black");

        // device_lost latching fails fast
        backend.device_lost = true;
        assert!(!backend.execute_frame(&mut tgt, 32, 32, &scratch, &[]));
        assert!(!backend.read_target_pixels(&mut tgt, 32, 32, &mut px));
        backend.device_lost = false;

        backend.free_texture(tex);
        backend.destroy_target(tgt);
        backend.destroy_target(msaa_tgt);
        backend.destroy_target(msaa_empty);
        backend.destroy_target(ssaa_empty);
    }

    #[test]
    fn vulkan_hardware_inflight_free_and_host_slab_allocator_stress() {
        let _turn = DriverTurn::take();
        let Ok(backend) = VulkanBackend::new(None) else {
            return;
        };
        let mut vk = GpuEngine::new(backend);
        let mut tgt = vk.backend.create_target().unwrap();
        let _ = vk.backend.ensure_target(&mut tgt, 64, 64, 0, 1).unwrap();

        let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
        let idx = [0u32, 2, 1, 1, 2, 3];
        let tex_pixels = [200u8, 100, 50, 255].repeat(16 * 16);

        // 1. Free textures and meshes immediately while uploads & frames are in flight across 8 frames.
        for frame in 0..8u32 {
            let tid = vk
                .upload_texture(Some(&tex_pixels), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
                .unwrap();
            // Also upload a texture and immediately free it while upload is still pending!
            let orphan_tid = vk
                .upload_texture(Some(&tex_pixels), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
                .unwrap();
            vk.backend.free_texture(orphan_tid);

            let mid = 100 + frame;
            let shift = (frame as f32) * 2.0;
            let pos = [shift, 0.0, 32.0 + shift, 0.0, shift, 32.0, 32.0 + shift, 32.0];
            assert!(vk.sync_mesh(mid, Some(&pos), Some(&uvs), Some(&idx)));

            let mut cmds = Vec::new();
            push_leaf(&mut cmds, mid, tid, 0, 0, 1.0, &[]);
            assert!(vk.draw_canvas_scene(&mut tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &cmds));

            // Immediately free both texture and mesh while frame is still in flight on GPU!
            vk.backend.free_texture(tid);
            vk.free_mesh(mid);
        }

        // 2. Stress test 500 deformed meshes across 6 frames in flight: host slab allocator must keep
        //    VkDeviceMemory allocations tiny (well below Vulkan's 4096 maxMemoryAllocationCount limit).
        let mesh_count = 500u32;
        let base_tex = vk
            .upload_texture(Some(&tex_pixels), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let init_pos = [0.0f32, 0.0, 8.0, 0.0, 0.0, 8.0, 8.0, 8.0];
        for id in 1..=mesh_count {
            assert!(vk.sync_mesh(id, Some(&init_pos), Some(&uvs), Some(&idx)));
        }
        let mut cmds = Vec::with_capacity(mesh_count as usize * 16);
        for id in 1..=mesh_count {
            push_leaf(&mut cmds, id, base_tex, 0, 0, 1.0, &[]);
        }
        for frame in 0..6u32 {
            let dx = (frame as f32) * 0.5;
            for id in 1..=mesh_count {
                let p = [dx, 0.0, 8.0 + dx, 0.0, dx, 8.0, 8.0 + dx, 8.0];
                assert!(vk.sync_mesh(id, Some(&p), None, None));
            }
            assert!(vk.draw_canvas_scene(&mut tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &cmds));
        }

        let slab_count = vk.backend.host_slabs.active_slab_count();
        assert!(
            slab_count <= 4,
            "HostSlabPool used {slab_count} VkDeviceMemory slabs for 500 deformed meshes across 6 frames (expected <= 4)"
        );

        let mut px = vec![0u8; 64 * 64 * 4];
        assert!(vk.backend.read_target_pixels(&mut tgt, 64, 64, &mut px));
        let off = (4 * 64 + 4) * 4;
        assert_eq!(&px[off..off + 4], &[200, 100, 50, 255]);

        for id in 1..=mesh_count {
            vk.free_mesh(id);
        }
        vk.backend.free_texture(base_tex);
        vk.backend.destroy_target(tgt);
    }
}
