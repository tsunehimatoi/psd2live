//! Vulkan 1.1 C ABI types, constants, structs, function pointer tables, and
//! dynamic platform loader discovery with zero external runtime crate dependencies.

use std::ffi::{c_char, c_void, CStr, CString};
use std::ptr;

// --- Dynamic library loader (zero external crates) ---

#[cfg(target_os = "windows")]
pub(super) const LOAD_LIBRARY_SEARCH_DEFAULT_DIRS: u32 = 0x0000_1000;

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
pub(super) struct DynamicLib {
    pub(super) handle: *mut c_void,
}

unsafe impl Send for DynamicLib {}
unsafe impl Sync for DynamicLib {}

impl DynamicLib {
    pub(super) unsafe fn load_vulkan() -> Option<&'static Self> {
        static LOADER: std::sync::OnceLock<Option<DynamicLib>> = std::sync::OnceLock::new();
        LOADER
            .get_or_init(|| Self::open_vulkan_once())
            .as_ref()
    }

    pub(super) unsafe fn open_vulkan_once() -> Option<Self> {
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

    pub(super) unsafe fn get_symbol(&self, name: &CStr) -> *const c_void {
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

pub(super) type VkBool32 = u32;
pub(super) type VkFlags = u32;
pub(super) type VkDeviceSize = u64;
pub(super) type VkResult = i32;
pub(super) type VkStructureType = u32;

// Dispatchable handles (pointer-sized on both 32-bit and 64-bit platforms)
pub(super) type VkInstance = *mut c_void;
pub(super) type VkPhysicalDevice = *mut c_void;
pub(super) type VkDevice = *mut c_void;
pub(super) type VkQueue = *mut c_void;
pub(super) type VkCommandBuffer = *mut c_void;

// Non-dispatchable handles (always 64-bit across all Vulkan ABIs)
pub(super) type VkDeviceMemory = u64;
pub(super) type VkBuffer = u64;
pub(super) type VkImage = u64;
pub(super) type VkImageView = u64;
pub(super) type VkSampler = u64;
pub(super) type VkShaderModule = u64;
pub(super) type VkDescriptorSetLayout = u64;
pub(super) type VkDescriptorPool = u64;
pub(super) type VkDescriptorSet = u64;
pub(super) type VkPipelineLayout = u64;
pub(super) type VkRenderPass = u64;
pub(super) type VkFramebuffer = u64;
pub(super) type VkPipeline = u64;
pub(super) type VkCommandPool = u64;
pub(super) type VkFence = u64;
pub(super) type VkPipelineCache = u64;
pub(super) type VkSemaphore = u64;

pub(super) const VK_FALSE: VkBool32 = 0;
pub(super) const VK_TRUE: VkBool32 = 1;
pub(super) const VK_SUCCESS: VkResult = 0;
pub(super) const VK_ERROR_OUT_OF_DEVICE_MEMORY: VkResult = -2;
pub(super) const VK_ERROR_DEVICE_LOST: VkResult = -4;
pub(super) const VK_ERROR_INCOMPATIBLE_DRIVER: VkResult = -9;
pub(super) const VK_ERROR_FRAGMENTED_POOL: VkResult = -12;
pub(super) const VK_ERROR_OUT_OF_POOL_MEMORY: VkResult = -1_000_069_000;
pub(super) const VK_SUBPASS_EXTERNAL: u32 = !0u32;
pub(super) const VK_QUEUE_FAMILY_IGNORED: u32 = !0u32;
pub(super) const VK_LOD_CLAMP_NONE: f32 = 1000.0;
pub(super) const VK_WHOLE_SIZE: VkDeviceSize = !0u64;

pub(super) const fn vk_make_version(major: u32, minor: u32, patch: u32) -> u32 {
    (major << 22) | (minor << 12) | patch
}

// VkStructureType
pub(super) const VK_STRUCTURE_TYPE_APPLICATION_INFO: VkStructureType = 0;
pub(super) const VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO: VkStructureType = 1;
pub(super) const VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO: VkStructureType = 2;
pub(super) const VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO: VkStructureType = 3;
pub(super) const VK_STRUCTURE_TYPE_SUBMIT_INFO: VkStructureType = 4;
pub(super) const VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO: VkStructureType = 5;
pub(super) const VK_STRUCTURE_TYPE_FENCE_CREATE_INFO: VkStructureType = 8;
pub(super) const VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO: VkStructureType = 12;
pub(super) const VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO: VkStructureType = 14;
pub(super) const VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO: VkStructureType = 15;
pub(super) const VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO: VkStructureType = 16;
pub(super) const VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO: VkStructureType = 18;
pub(super) const VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO: VkStructureType = 19;
pub(super) const VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO: VkStructureType = 20;
pub(super) const VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO: VkStructureType = 22;
pub(super) const VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO: VkStructureType = 23;
pub(super) const VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO: VkStructureType = 24;
pub(super) const VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO: VkStructureType = 25;
pub(super) const VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO: VkStructureType = 26;
pub(super) const VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO: VkStructureType = 27;
pub(super) const VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO: VkStructureType = 28;
pub(super) const VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO: VkStructureType = 30;
pub(super) const VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO: VkStructureType = 31;
pub(super) const VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO: VkStructureType = 32;
pub(super) const VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO: VkStructureType = 33;
pub(super) const VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO: VkStructureType = 34;
pub(super) const VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET: VkStructureType = 35;
pub(super) const VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO: VkStructureType = 37;
pub(super) const VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO: VkStructureType = 38;
pub(super) const VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO: VkStructureType = 39;
pub(super) const VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO: VkStructureType = 40;
pub(super) const VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO: VkStructureType = 42;
pub(super) const VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO: VkStructureType = 43;
pub(super) const VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER: VkStructureType = 45;

// VkInstanceCreateFlagBits
pub(super) const VK_INSTANCE_CREATE_ENUMERATE_PORTABILITY_BIT_KHR: VkFlags = 0x0000_0001;

// VkFormat
pub(super) const VK_FORMAT_R8G8B8A8_UNORM: u32 = 37;
pub(super) const VK_FORMAT_B8G8R8A8_UNORM: u32 = 44;
pub(super) const VK_FORMAT_R32G32_SFLOAT: u32 = 103;
pub(super) const VK_FORMAT_S8_UINT: u32 = 127;
pub(super) const VK_FORMAT_D16_UNORM_S8_UINT: u32 = 128;
pub(super) const VK_FORMAT_D24_UNORM_S8_UINT: u32 = 129;
pub(super) const VK_FORMAT_D32_SFLOAT_S8_UINT: u32 = 130;

// VkFormatFeatureFlagBits
pub(super) const VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT: VkFlags = 0x0000_0001;
pub(super) const VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT: VkFlags = 0x0000_0080;
pub(super) const VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT: VkFlags = 0x0000_0100;
pub(super) const VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT: VkFlags = 0x0000_0200;
pub(super) const VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT: VkFlags = 0x0000_1000;
pub(super) const VK_FORMAT_FEATURE_TRANSFER_SRC_BIT: VkFlags = 0x0000_4000;
pub(super) const VK_FORMAT_FEATURE_TRANSFER_DST_BIT: VkFlags = 0x0000_8000;

// VkPhysicalDeviceType
pub(super) const VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: u32 = 1;
pub(super) const VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU: u32 = 2;
pub(super) const VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU: u32 = 3;
pub(super) const VK_PHYSICAL_DEVICE_TYPE_CPU: u32 = 4;

// VkQueueFlagBits
pub(super) const VK_QUEUE_GRAPHICS_BIT: VkFlags = 0x0000_0001;

// VkMemoryPropertyFlagBits
pub(super) const VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT: VkFlags = 0x0000_0001;
pub(super) const VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT: VkFlags = 0x0000_0002;
pub(super) const VK_MEMORY_PROPERTY_HOST_COHERENT_BIT: VkFlags = 0x0000_0004;
pub(super) const VK_MEMORY_PROPERTY_HOST_CACHED_BIT: VkFlags = 0x0000_0008;

// VkBufferUsageFlagBits
pub(super) const VK_BUFFER_USAGE_TRANSFER_SRC_BIT: VkFlags = 0x0000_0001;
pub(super) const VK_BUFFER_USAGE_TRANSFER_DST_BIT: VkFlags = 0x0000_0002;
pub(super) const VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT: VkFlags = 0x0000_0010;
pub(super) const VK_BUFFER_USAGE_INDEX_BUFFER_BIT: VkFlags = 0x0000_0040;
pub(super) const VK_BUFFER_USAGE_VERTEX_BUFFER_BIT: VkFlags = 0x0000_0080;

// VkImageType / VkImageViewType / VkImageTiling / VkSharingMode
pub(super) const VK_IMAGE_TYPE_2D: u32 = 1;
pub(super) const VK_IMAGE_VIEW_TYPE_2D: u32 = 1;
pub(super) const VK_IMAGE_TILING_OPTIMAL: u32 = 0;
pub(super) const VK_SHARING_MODE_EXCLUSIVE: u32 = 0;

// VkImageUsageFlagBits
pub(super) const VK_IMAGE_USAGE_TRANSFER_SRC_BIT: VkFlags = 0x0000_0001;
pub(super) const VK_IMAGE_USAGE_TRANSFER_DST_BIT: VkFlags = 0x0000_0002;
pub(super) const VK_IMAGE_USAGE_SAMPLED_BIT: VkFlags = 0x0000_0004;
pub(super) const VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT: VkFlags = 0x0000_0010;
pub(super) const VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT: VkFlags = 0x0000_0020;

// VkImageLayout
pub(super) const VK_IMAGE_LAYOUT_UNDEFINED: u32 = 0;
pub(super) const VK_IMAGE_LAYOUT_GENERAL: u32 = 1;
pub(super) const VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL: u32 = 2;
pub(super) const VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL: u32 = 3;
pub(super) const VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL: u32 = 5;
pub(super) const VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL: u32 = 6;
pub(super) const VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL: u32 = 7;
pub(super) const VK_IMAGE_LAYOUT_PRESENT_SRC_KHR: u32 = 1000001002;

// VkImageAspectFlagBits
pub(super) const VK_IMAGE_ASPECT_COLOR_BIT: VkFlags = 0x0000_0001;
pub(super) const VK_IMAGE_ASPECT_DEPTH_BIT: VkFlags = 0x0000_0002;
pub(super) const VK_IMAGE_ASPECT_STENCIL_BIT: VkFlags = 0x0000_0004;

// VkPipelineStageFlagBits
pub(super) const VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT: VkFlags = 0x0000_0001;
pub(super) const VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT: VkFlags = 0x0000_0080;
pub(super) const VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT: VkFlags = 0x0000_0100;
pub(super) const VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT: VkFlags = 0x0000_0200;
pub(super) const VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT: VkFlags = 0x0000_0400;
pub(super) const VK_PIPELINE_STAGE_TRANSFER_BIT: VkFlags = 0x0000_1000;
pub(super) const VK_PIPELINE_STAGE_ALL_COMMANDS_BIT: VkFlags = 0x0001_0000;

// VkAccessFlagBits
pub(super) const VK_ACCESS_SHADER_READ_BIT: VkFlags = 0x0000_0020;
pub(super) const VK_ACCESS_COLOR_ATTACHMENT_READ_BIT: VkFlags = 0x0000_0080;
pub(super) const VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT: VkFlags = 0x0000_0100;
pub(super) const VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT: VkFlags = 0x0000_0200;
pub(super) const VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT: VkFlags = 0x0000_0400;
pub(super) const VK_ACCESS_TRANSFER_READ_BIT: VkFlags = 0x0000_0800;
pub(super) const VK_ACCESS_TRANSFER_WRITE_BIT: VkFlags = 0x0000_1000;

// VkShaderStageFlagBits
pub(super) const VK_SHADER_STAGE_VERTEX_BIT: VkFlags = 0x0000_0001;
pub(super) const VK_SHADER_STAGE_FRAGMENT_BIT: VkFlags = 0x0000_0010;

// VkDescriptorType
pub(super) const VK_DESCRIPTOR_TYPE_SAMPLER: u32 = 0;
pub(super) const VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE: u32 = 2;
pub(super) const VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC: u32 = 8;

// VkFilter / VkSamplerMipmapMode / VkSamplerAddressMode
pub(super) const VK_FILTER_NEAREST: u32 = 0;
pub(super) const VK_FILTER_LINEAR: u32 = 1;
pub(super) const VK_SAMPLER_MIPMAP_MODE_NEAREST: u32 = 0;
pub(super) const VK_SAMPLER_MIPMAP_MODE_LINEAR: u32 = 1;
pub(super) const VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE: u32 = 2;

// VkAttachmentLoadOp / StoreOp / SubpassContents / PipelineBindPoint
pub(super) const VK_ATTACHMENT_LOAD_OP_LOAD: u32 = 0;
pub(super) const VK_ATTACHMENT_STORE_OP_STORE: u32 = 0;
pub(super) const VK_ATTACHMENT_LOAD_OP_DONT_CARE: u32 = 2;
pub(super) const VK_ATTACHMENT_STORE_OP_DONT_CARE: u32 = 1;
pub(super) const VK_SUBPASS_CONTENTS_INLINE: u32 = 0;
pub(super) const VK_PIPELINE_BIND_POINT_GRAPHICS: u32 = 0;

// VkVertexInputRate / VkPrimitiveTopology / VkPolygonMode / VkCullMode / VkFrontFace
pub(super) const VK_VERTEX_INPUT_RATE_VERTEX: u32 = 0;
pub(super) const VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST: u32 = 3;
pub(super) const VK_POLYGON_MODE_FILL: u32 = 0;
pub(super) const VK_CULL_MODE_NONE: VkFlags = 0;
pub(super) const VK_CULL_MODE_FRONT_BIT: VkFlags = 1;
pub(super) const VK_CULL_MODE_BACK_BIT: VkFlags = 2;
pub(super) const VK_FRONT_FACE_COUNTER_CLOCKWISE: u32 = 0;

// VkBlendFactor / VkBlendOp / VkStencilOp / VkCompareOp / VkDynamicState / VkIndexType
pub(super) const VK_BLEND_FACTOR_ZERO: u32 = 0;
pub(super) const VK_BLEND_FACTOR_ONE: u32 = 1;
pub(super) const VK_BLEND_FACTOR_DST_COLOR: u32 = 4;
pub(super) const VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA: u32 = 7;
pub(super) const VK_BLEND_OP_ADD: u32 = 0;

pub(super) const VK_STENCIL_OP_KEEP: u32 = 0;
pub(super) const VK_STENCIL_OP_REPLACE: u32 = 2;

pub(super) const VK_COMPARE_OP_EQUAL: u32 = 2;
pub(super) const VK_COMPARE_OP_ALWAYS: u32 = 7;

pub(super) const VK_DYNAMIC_STATE_VIEWPORT: u32 = 0;
pub(super) const VK_DYNAMIC_STATE_SCISSOR: u32 = 1;
pub(super) const VK_INDEX_TYPE_UINT32: u32 = 1;

// VkCommandPoolCreateFlagBits / VkCommandBufferLevel / VkCommandBufferUsageFlagBits / VkFenceCreateFlagBits
pub(super) const VK_COMMAND_POOL_CREATE_TRANSIENT_BIT: VkFlags = 0x0000_0001;
pub(super) const VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT: VkFlags = 0x0000_0002;
pub(super) const VK_COMMAND_BUFFER_LEVEL_PRIMARY: u32 = 0;
pub(super) const VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT: VkFlags = 0x0000_0001;
pub(super) const VK_FENCE_CREATE_SIGNALED_BIT: VkFlags = 0x0000_0001;

// Feature index in VkPhysicalDeviceFeatures ([VkBool32; 55])
pub(super) const FEAT_SAMPLER_ANISOTROPY: usize = 19;

// --- Vulkan C ABI structs ---

#[repr(C)]
pub(super) struct VkApplicationInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) pApplicationName: *const c_char,
    pub(super) applicationVersion: u32,
    pub(super) pEngineName: *const c_char,
    pub(super) engineVersion: u32,
    pub(super) apiVersion: u32,
}

#[repr(C)]
pub(super) struct VkInstanceCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) pApplicationInfo: *const VkApplicationInfo,
    pub(super) enabledLayerCount: u32,
    pub(super) ppEnabledLayerNames: *const *const c_char,
    pub(super) enabledExtensionCount: u32,
    pub(super) ppEnabledExtensionNames: *const *const c_char,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
pub(super) struct VkExtensionProperties {
    pub(super) extensionName: [c_char; 256],
    pub(super) specVersion: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkExtent3D {
    pub(super) width: u32,
    pub(super) height: u32,
    pub(super) depth: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkOffset3D {
    pub(super) x: i32,
    pub(super) y: i32,
    pub(super) z: i32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkOffset2D {
    pub(super) x: i32,
    pub(super) y: i32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkExtent2D {
    pub(super) width: u32,
    pub(super) height: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkRect2D {
    pub(super) offset: VkOffset2D,
    pub(super) extent: VkExtent2D,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkViewport {
    pub(super) x: f32,
    pub(super) y: f32,
    pub(super) width: f32,
    pub(super) height: f32,
    pub(super) minDepth: f32,
    pub(super) maxDepth: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
pub(super) struct VkQueueFamilyProperties {
    pub(super) queueFlags: VkFlags,
    pub(super) queueCount: u32,
    pub(super) timestampValidBits: u32,
    pub(super) minImageTransferGranularity: VkExtent3D,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
pub(super) struct VkPhysicalDeviceLimits {
    pub(super) maxImageDimension1D: u32,
    pub(super) maxImageDimension2D: u32,
    pub(super) maxImageDimension3D: u32,
    pub(super) maxImageDimensionCube: u32,
    pub(super) maxImageArrayLayers: u32,
    pub(super) maxTexelBufferElements: u32,
    pub(super) maxUniformBufferRange: u32,
    pub(super) maxStorageBufferRange: u32,
    pub(super) maxPushConstantsSize: u32,
    pub(super) maxMemoryAllocationCount: u32,
    pub(super) maxSamplerAllocationCount: u32,
    pub(super) bufferImageGranularity: VkDeviceSize,
    pub(super) sparseAddressSpaceSize: VkDeviceSize,
    pub(super) maxBoundDescriptorSets: u32,
    pub(super) maxPerStageDescriptorSamplers: u32,
    pub(super) maxPerStageDescriptorUniformBuffers: u32,
    pub(super) maxPerStageDescriptorStorageBuffers: u32,
    pub(super) maxPerStageDescriptorSampledImages: u32,
    pub(super) maxPerStageDescriptorStorageImages: u32,
    pub(super) maxPerStageDescriptorInputAttachments: u32,
    pub(super) maxPerStageResources: u32,
    pub(super) maxDescriptorSetSamplers: u32,
    pub(super) maxDescriptorSetUniformBuffers: u32,
    pub(super) maxDescriptorSetUniformBuffersDynamic: u32,
    pub(super) maxDescriptorSetStorageBuffers: u32,
    pub(super) maxDescriptorSetStorageBuffersDynamic: u32,
    pub(super) maxDescriptorSetSampledImages: u32,
    pub(super) maxDescriptorSetStorageImages: u32,
    pub(super) maxDescriptorSetInputAttachments: u32,
    pub(super) maxVertexInputAttributes: u32,
    pub(super) maxVertexInputBindings: u32,
    pub(super) maxVertexInputAttributeOffset: u32,
    pub(super) maxVertexInputBindingStride: u32,
    pub(super) maxVertexOutputComponents: u32,
    pub(super) maxTessellationGenerationLevel: u32,
    pub(super) maxTessellationPatchSize: u32,
    pub(super) maxTessellationControlPerVertexInputComponents: u32,
    pub(super) maxTessellationControlPerVertexOutputComponents: u32,
    pub(super) maxTessellationControlPerPatchOutputComponents: u32,
    pub(super) maxTessellationControlTotalOutputComponents: u32,
    pub(super) maxTessellationEvaluationInputComponents: u32,
    pub(super) maxTessellationEvaluationOutputComponents: u32,
    pub(super) maxGeometryShaderInvocations: u32,
    pub(super) maxGeometryInputComponents: u32,
    pub(super) maxGeometryOutputComponents: u32,
    pub(super) maxGeometryOutputVertices: u32,
    pub(super) maxGeometryTotalOutputComponents: u32,
    pub(super) maxFragmentInputComponents: u32,
    pub(super) maxFragmentOutputAttachments: u32,
    pub(super) maxFragmentDualSrcAttachments: u32,
    pub(super) maxFragmentCombinedOutputResources: u32,
    pub(super) maxComputeSharedMemorySize: u32,
    pub(super) maxComputeWorkGroupCount: [u32; 3],
    pub(super) maxComputeWorkGroupInvocations: u32,
    pub(super) maxComputeWorkGroupSize: [u32; 3],
    pub(super) subPixelPrecisionBits: u32,
    pub(super) subTexelPrecisionBits: u32,
    pub(super) mipmapPrecisionBits: u32,
    pub(super) maxDrawIndexedIndexValue: u32,
    pub(super) maxDrawIndirectCount: u32,
    pub(super) maxSamplerLodBias: f32,
    pub(super) maxSamplerAnisotropy: f32,
    pub(super) maxViewports: u32,
    pub(super) maxViewportDimensions: [u32; 2],
    pub(super) viewportBoundsRange: [f32; 2],
    pub(super) viewportSubPixelBits: u32,
    pub(super) minMemoryMapAlignment: usize,
    pub(super) minTexelBufferOffsetAlignment: VkDeviceSize,
    pub(super) minUniformBufferOffsetAlignment: VkDeviceSize,
    pub(super) minStorageBufferOffsetAlignment: VkDeviceSize,
    pub(super) minTexelOffset: i32,
    pub(super) maxTexelOffset: u32,
    pub(super) minTexelGatherOffset: i32,
    pub(super) maxTexelGatherOffset: u32,
    pub(super) minInterpolationOffset: f32,
    pub(super) maxInterpolationOffset: f32,
    pub(super) subPixelInterpolationOffsetBits: u32,
    pub(super) maxFramebufferWidth: u32,
    pub(super) maxFramebufferHeight: u32,
    pub(super) maxFramebufferLayers: u32,
    pub(super) framebufferColorSampleCounts: VkFlags,
    pub(super) framebufferDepthSampleCounts: VkFlags,
    pub(super) framebufferStencilSampleCounts: VkFlags,
    pub(super) framebufferNoAttachmentsSampleCounts: VkFlags,
    pub(super) maxColorAttachments: u32,
    pub(super) sampledImageColorSampleCounts: VkFlags,
    pub(super) sampledImageIntegerSampleCounts: VkFlags,
    pub(super) sampledImageDepthSampleCounts: VkFlags,
    pub(super) sampledImageStencilSampleCounts: VkFlags,
    pub(super) storageImageSampleCounts: VkFlags,
    pub(super) maxSampleMaskWords: u32,
    pub(super) timestampComputeAndGraphics: VkBool32,
    pub(super) timestampPeriod: f32,
    pub(super) maxClipDistances: u32,
    pub(super) maxCullDistances: u32,
    pub(super) maxCombinedClipAndCullDistances: u32,
    pub(super) discreteQueuePriorities: u32,
    pub(super) pointSizeRange: [f32; 2],
    pub(super) lineWidthRange: [f32; 2],
    pub(super) pointSizeGranularity: f32,
    pub(super) lineWidthGranularity: f32,
    pub(super) strictLines: VkBool32,
    pub(super) standardSampleLocations: VkBool32,
    pub(super) optimalBufferCopyOffsetAlignment: VkDeviceSize,
    pub(super) optimalBufferCopyRowPitchAlignment: VkDeviceSize,
    pub(super) nonCoherentAtomSize: VkDeviceSize,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
pub(super) struct VkPhysicalDeviceSparseProperties {
    pub(super) residencyStandard2DBlockShape: VkBool32,
    pub(super) residencyStandard2DMultisampleBlockShape: VkBool32,
    pub(super) residencyStandard3DBlockShape: VkBool32,
    pub(super) residencyAlignedMipSize: VkBool32,
    pub(super) residencyNonResidentStrict: VkBool32,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
pub(super) struct VkPhysicalDeviceProperties {
    pub(super) apiVersion: u32,
    pub(super) driverVersion: u32,
    pub(super) vendorID: u32,
    pub(super) deviceID: u32,
    pub(super) deviceType: u32,
    pub(super) deviceName: [c_char; 256],
    pub(super) pipelineCacheUUID: [u8; 16],
    pub(super) limits: VkPhysicalDeviceLimits,
    pub(super) sparseProperties: VkPhysicalDeviceSparseProperties,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkPhysicalDeviceFeatures {
    pub(super) bits: [VkBool32; 55],
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
pub(super) struct VkMemoryType {
    pub(super) propertyFlags: VkFlags,
    pub(super) heapIndex: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
pub(super) struct VkMemoryHeap {
    pub(super) size: VkDeviceSize,
    pub(super) flags: VkFlags,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
pub(super) struct VkPhysicalDeviceMemoryProperties {
    pub(super) memoryTypeCount: u32,
    pub(super) memoryTypes: [VkMemoryType; 32],
    pub(super) memoryHeapCount: u32,
    pub(super) memoryHeaps: [VkMemoryHeap; 16],
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
pub(super) struct VkFormatProperties {
    pub(super) linearTilingFeatures: VkFlags,
    pub(super) optimalTilingFeatures: VkFlags,
    pub(super) bufferFeatures: VkFlags,
}

#[repr(C)]
#[derive(Clone, Copy)]
#[allow(dead_code)]
pub(super) struct VkImageFormatProperties {
    pub(super) maxExtent: VkExtent3D,
    pub(super) maxMipLevels: u32,
    pub(super) maxArrayLayers: u32,
    pub(super) sampleCounts: VkFlags,
    pub(super) maxResourceSize: VkDeviceSize,
}

#[repr(C)]
pub(super) struct VkDeviceQueueCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) queueFamilyIndex: u32,
    pub(super) queueCount: u32,
    pub(super) pQueuePriorities: *const f32,
}

#[repr(C)]
pub(super) struct VkDeviceCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) queueCreateInfoCount: u32,
    pub(super) pQueueCreateInfos: *const VkDeviceQueueCreateInfo,
    pub(super) enabledLayerCount: u32,
    pub(super) ppEnabledLayerNames: *const *const c_char,
    pub(super) enabledExtensionCount: u32,
    pub(super) ppEnabledExtensionNames: *const *const c_char,
    pub(super) pEnabledFeatures: *const VkPhysicalDeviceFeatures,
}

#[repr(C)]
pub(super) struct VkMemoryRequirements {
    pub(super) size: VkDeviceSize,
    pub(super) alignment: VkDeviceSize,
    pub(super) memoryTypeBits: u32,
}

#[repr(C)]
pub(super) struct VkMemoryAllocateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) allocationSize: VkDeviceSize,
    pub(super) memoryTypeIndex: u32,
}

#[repr(C)]
pub(super) struct VkBufferCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) size: VkDeviceSize,
    pub(super) usage: VkFlags,
    pub(super) sharingMode: u32,
    pub(super) queueFamilyIndexCount: u32,
    pub(super) pQueueFamilyIndices: *const u32,
}

#[repr(C)]
pub(super) struct VkImageCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) imageType: u32,
    pub(super) format: u32,
    pub(super) extent: VkExtent3D,
    pub(super) mipLevels: u32,
    pub(super) arrayLayers: u32,
    pub(super) samples: VkFlags,
    pub(super) tiling: u32,
    pub(super) usage: VkFlags,
    pub(super) sharingMode: u32,
    pub(super) queueFamilyIndexCount: u32,
    pub(super) pQueueFamilyIndices: *const u32,
    pub(super) initialLayout: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkComponentMapping {
    pub(super) r: u32,
    pub(super) g: u32,
    pub(super) b: u32,
    pub(super) a: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkImageSubresourceRange {
    pub(super) aspectMask: VkFlags,
    pub(super) baseMipLevel: u32,
    pub(super) levelCount: u32,
    pub(super) baseArrayLayer: u32,
    pub(super) layerCount: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkImageSubresourceLayers {
    pub(super) aspectMask: VkFlags,
    pub(super) mipLevel: u32,
    pub(super) baseArrayLayer: u32,
    pub(super) layerCount: u32,
}

#[repr(C)]
pub(super) struct VkImageViewCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) image: VkImage,
    pub(super) viewType: u32,
    pub(super) format: u32,
    pub(super) components: VkComponentMapping,
    pub(super) subresourceRange: VkImageSubresourceRange,
}

#[repr(C)]
pub(super) struct VkSamplerCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) magFilter: u32,
    pub(super) minFilter: u32,
    pub(super) mipmapMode: u32,
    pub(super) addressModeU: u32,
    pub(super) addressModeV: u32,
    pub(super) addressModeW: u32,
    pub(super) mipLodBias: f32,
    pub(super) anisotropyEnable: VkBool32,
    pub(super) maxAnisotropy: f32,
    pub(super) compareEnable: VkBool32,
    pub(super) compareOp: u32,
    pub(super) minLod: f32,
    pub(super) maxLod: f32,
    pub(super) borderColor: u32,
    pub(super) unnormalizedCoordinates: VkBool32,
}

#[repr(C)]
pub(super) struct VkShaderModuleCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) codeSize: usize,
    pub(super) pCode: *const u32,
}

#[repr(C)]
pub(super) struct VkDescriptorSetLayoutBinding {
    pub(super) binding: u32,
    pub(super) descriptorType: u32,
    pub(super) descriptorCount: u32,
    pub(super) stageFlags: VkFlags,
    pub(super) pImmutableSamplers: *const VkSampler,
}

#[repr(C)]
pub(super) struct VkDescriptorSetLayoutCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) bindingCount: u32,
    pub(super) pBindings: *const VkDescriptorSetLayoutBinding,
}

#[repr(C)]
pub(super) struct VkDescriptorPoolSize {
    pub(super) typ: u32,
    pub(super) descriptorCount: u32,
}

#[repr(C)]
pub(super) struct VkDescriptorPoolCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) maxSets: u32,
    pub(super) poolSizeCount: u32,
    pub(super) pPoolSizes: *const VkDescriptorPoolSize,
}

#[repr(C)]
pub(super) struct VkDescriptorSetAllocateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) descriptorPool: VkDescriptorPool,
    pub(super) descriptorSetCount: u32,
    pub(super) pSetLayouts: *const VkDescriptorSetLayout,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkDescriptorImageInfo {
    pub(super) sampler: VkSampler,
    pub(super) imageView: VkImageView,
    pub(super) imageLayout: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkDescriptorBufferInfo {
    pub(super) buffer: VkBuffer,
    pub(super) offset: VkDeviceSize,
    pub(super) range: VkDeviceSize,
}

#[repr(C)]
pub(super) struct VkWriteDescriptorSet {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) dstSet: VkDescriptorSet,
    pub(super) dstBinding: u32,
    pub(super) dstArrayElement: u32,
    pub(super) descriptorCount: u32,
    pub(super) descriptorType: u32,
    pub(super) pImageInfo: *const VkDescriptorImageInfo,
    pub(super) pBufferInfo: *const VkDescriptorBufferInfo,
    pub(super) pTexelBufferView: *const u64,
}

#[repr(C)]
pub(super) struct VkPipelineLayoutCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) setLayoutCount: u32,
    pub(super) pSetLayouts: *const VkDescriptorSetLayout,
    pub(super) pushConstantRangeCount: u32,
    pub(super) pPushConstantRanges: *const c_void,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkAttachmentDescription {
    pub(super) flags: VkFlags,
    pub(super) format: u32,
    pub(super) samples: VkFlags,
    pub(super) loadOp: u32,
    pub(super) storeOp: u32,
    pub(super) stencilLoadOp: u32,
    pub(super) stencilStoreOp: u32,
    pub(super) initialLayout: u32,
    pub(super) finalLayout: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkAttachmentReference {
    pub(super) attachment: u32,
    pub(super) layout: u32,
}

#[repr(C)]
pub(super) struct VkSubpassDescription {
    pub(super) flags: VkFlags,
    pub(super) pipelineBindPoint: u32,
    pub(super) inputAttachmentCount: u32,
    pub(super) pInputAttachments: *const VkAttachmentReference,
    pub(super) colorAttachmentCount: u32,
    pub(super) pColorAttachments: *const VkAttachmentReference,
    pub(super) pResolveAttachments: *const VkAttachmentReference,
    pub(super) pDepthStencilAttachment: *const VkAttachmentReference,
    pub(super) preserveAttachmentCount: u32,
    pub(super) pPreserveAttachments: *const u32,
}

#[repr(C)]
pub(super) struct VkSubpassDependency {
    pub(super) srcSubpass: u32,
    pub(super) dstSubpass: u32,
    pub(super) srcStageMask: VkFlags,
    pub(super) dstStageMask: VkFlags,
    pub(super) srcAccessMask: VkFlags,
    pub(super) dstAccessMask: VkFlags,
    pub(super) dependencyFlags: VkFlags,
}

#[repr(C)]
pub(super) struct VkRenderPassCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) attachmentCount: u32,
    pub(super) pAttachments: *const VkAttachmentDescription,
    pub(super) subpassCount: u32,
    pub(super) pSubpasses: *const VkSubpassDescription,
    pub(super) dependencyCount: u32,
    pub(super) pDependencies: *const VkSubpassDependency,
}

#[repr(C)]
pub(super) struct VkFramebufferCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) renderPass: VkRenderPass,
    pub(super) attachmentCount: u32,
    pub(super) pAttachments: *const VkImageView,
    pub(super) width: u32,
    pub(super) height: u32,
    pub(super) layers: u32,
}

#[repr(C)]
pub(super) struct VkPipelineShaderStageCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) stage: VkFlags,
    pub(super) module: VkShaderModule,
    pub(super) pName: *const c_char,
    pub(super) pSpecializationInfo: *const c_void,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkVertexInputBindingDescription {
    pub(super) binding: u32,
    pub(super) stride: u32,
    pub(super) inputRate: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkVertexInputAttributeDescription {
    pub(super) location: u32,
    pub(super) binding: u32,
    pub(super) format: u32,
    pub(super) offset: u32,
}

#[repr(C)]
pub(super) struct VkPipelineVertexInputStateCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) vertexBindingDescriptionCount: u32,
    pub(super) pVertexBindingDescriptions: *const VkVertexInputBindingDescription,
    pub(super) vertexAttributeDescriptionCount: u32,
    pub(super) pVertexAttributeDescriptions: *const VkVertexInputAttributeDescription,
}

#[repr(C)]
pub(super) struct VkPipelineInputAssemblyStateCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) topology: u32,
    pub(super) primitiveRestartEnable: VkBool32,
}

#[repr(C)]
pub(super) struct VkPipelineViewportStateCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) viewportCount: u32,
    pub(super) pViewports: *const VkViewport,
    pub(super) scissorCount: u32,
    pub(super) pScissors: *const VkRect2D,
}

#[repr(C)]
pub(super) struct VkPipelineRasterizationStateCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) depthClampEnable: VkBool32,
    pub(super) rasterizerDiscardEnable: VkBool32,
    pub(super) polygonMode: u32,
    pub(super) cullMode: VkFlags,
    pub(super) frontFace: u32,
    pub(super) depthBiasEnable: VkBool32,
    pub(super) depthBiasConstantFactor: f32,
    pub(super) depthBiasClamp: f32,
    pub(super) depthBiasSlopeFactor: f32,
    pub(super) lineWidth: f32,
}

#[repr(C)]
pub(super) struct VkPipelineMultisampleStateCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) rasterizationSamples: VkFlags,
    pub(super) sampleShadingEnable: VkBool32,
    pub(super) minSampleShading: f32,
    pub(super) pSampleMask: *const u32,
    pub(super) alphaToCoverageEnable: VkBool32,
    pub(super) alphaToOneEnable: VkBool32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkStencilOpState {
    pub(super) failOp: u32,
    pub(super) passOp: u32,
    pub(super) depthFailOp: u32,
    pub(super) compareOp: u32,
    pub(super) compareMask: u32,
    pub(super) writeMask: u32,
    pub(super) reference: u32,
}

#[repr(C)]
pub(super) struct VkPipelineDepthStencilStateCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) depthTestEnable: VkBool32,
    pub(super) depthWriteEnable: VkBool32,
    pub(super) depthCompareOp: u32,
    pub(super) depthBoundsTestEnable: VkBool32,
    pub(super) stencilTestEnable: VkBool32,
    pub(super) front: VkStencilOpState,
    pub(super) back: VkStencilOpState,
    pub(super) minDepthBounds: f32,
    pub(super) maxDepthBounds: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkPipelineColorBlendAttachmentState {
    pub(super) blendEnable: VkBool32,
    pub(super) srcColorBlendFactor: u32,
    pub(super) dstColorBlendFactor: u32,
    pub(super) colorBlendOp: u32,
    pub(super) srcAlphaBlendFactor: u32,
    pub(super) dstAlphaBlendFactor: u32,
    pub(super) alphaBlendOp: u32,
    pub(super) colorWriteMask: VkFlags,
}

#[repr(C)]
pub(super) struct VkPipelineColorBlendStateCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) logicOpEnable: VkBool32,
    pub(super) logicOp: u32,
    pub(super) attachmentCount: u32,
    pub(super) pAttachments: *const VkPipelineColorBlendAttachmentState,
    pub(super) blendConstants: [f32; 4],
}

#[repr(C)]
pub(super) struct VkPipelineDynamicStateCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) dynamicStateCount: u32,
    pub(super) pDynamicStates: *const u32,
}

#[repr(C)]
pub(super) struct VkGraphicsPipelineCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) stageCount: u32,
    pub(super) pStages: *const VkPipelineShaderStageCreateInfo,
    pub(super) pVertexInputState: *const VkPipelineVertexInputStateCreateInfo,
    pub(super) pInputAssemblyState: *const VkPipelineInputAssemblyStateCreateInfo,
    pub(super) pTessellationState: *const c_void,
    pub(super) pViewportState: *const VkPipelineViewportStateCreateInfo,
    pub(super) pRasterizationState: *const VkPipelineRasterizationStateCreateInfo,
    pub(super) pMultisampleState: *const VkPipelineMultisampleStateCreateInfo,
    pub(super) pDepthStencilState: *const VkPipelineDepthStencilStateCreateInfo,
    pub(super) pColorBlendState: *const VkPipelineColorBlendStateCreateInfo,
    pub(super) pDynamicState: *const VkPipelineDynamicStateCreateInfo,
    pub(super) layout: VkPipelineLayout,
    pub(super) renderPass: VkRenderPass,
    pub(super) subpass: u32,
    pub(super) basePipelineHandle: VkPipeline,
    pub(super) basePipelineIndex: i32,
}

#[repr(C)]
pub(super) struct VkCommandPoolCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) queueFamilyIndex: u32,
}

#[repr(C)]
pub(super) struct VkCommandBufferAllocateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) commandPool: VkCommandPool,
    pub(super) level: u32,
    pub(super) commandBufferCount: u32,
}

#[repr(C)]
pub(super) struct VkCommandBufferBeginInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
    pub(super) pInheritanceInfo: *const c_void,
}

#[repr(C)]
pub(super) struct VkFenceCreateInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) flags: VkFlags,
}

#[repr(C)]
pub(super) struct VkSubmitInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) waitSemaphoreCount: u32,
    pub(super) pWaitSemaphores: *const VkSemaphore,
    pub(super) pWaitDstStageMask: *const VkFlags,
    pub(super) commandBufferCount: u32,
    pub(super) pCommandBuffers: *const VkCommandBuffer,
    pub(super) signalSemaphoreCount: u32,
    pub(super) pSignalSemaphores: *const VkSemaphore,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) union VkClearColorValue {
    pub(super) float32: [f32; 4],
    pub(super) int32: [i32; 4],
    pub(super) uint32: [u32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkClearDepthStencilValue {
    pub(super) depth: f32,
    pub(super) stencil: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) union VkClearValue {
    pub(super) color: VkClearColorValue,
    pub(super) depthStencil: VkClearDepthStencilValue,
}

#[repr(C)]
pub(super) struct VkRenderPassBeginInfo {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) renderPass: VkRenderPass,
    pub(super) framebuffer: VkFramebuffer,
    pub(super) renderArea: VkRect2D,
    pub(super) clearValueCount: u32,
    pub(super) pClearValues: *const VkClearValue,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkClearAttachment {
    pub(super) aspectMask: VkFlags,
    pub(super) colorAttachment: u32,
    pub(super) clearValue: VkClearValue,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct VkClearRect {
    pub(super) rect: VkRect2D,
    pub(super) baseArrayLayer: u32,
    pub(super) layerCount: u32,
}

#[repr(C)]
pub(super) struct VkImageMemoryBarrier {
    pub(super) sType: VkStructureType,
    pub(super) pNext: *const c_void,
    pub(super) srcAccessMask: VkFlags,
    pub(super) dstAccessMask: VkFlags,
    pub(super) oldLayout: u32,
    pub(super) newLayout: u32,
    pub(super) srcQueueFamilyIndex: u32,
    pub(super) dstQueueFamilyIndex: u32,
    pub(super) image: VkImage,
    pub(super) subresourceRange: VkImageSubresourceRange,
}

#[repr(C)]
pub(super) struct VkBufferImageCopy {
    pub(super) bufferOffset: VkDeviceSize,
    pub(super) bufferRowLength: u32,
    pub(super) bufferImageHeight: u32,
    pub(super) imageSubresource: VkImageSubresourceLayers,
    pub(super) imageOffset: VkOffset3D,
    pub(super) imageExtent: VkExtent3D,
}

#[repr(C)]
pub(super) struct VkImageCopy {
    pub(super) srcSubresource: VkImageSubresourceLayers,
    pub(super) srcOffset: VkOffset3D,
    pub(super) dstSubresource: VkImageSubresourceLayers,
    pub(super) dstOffset: VkOffset3D,
    pub(super) extent: VkExtent3D,
}

#[repr(C)]
pub(super) struct VkImageResolve {
    pub(super) srcSubresource: VkImageSubresourceLayers,
    pub(super) srcOffset: VkOffset3D,
    pub(super) dstSubresource: VkImageSubresourceLayers,
    pub(super) dstOffset: VkOffset3D,
    pub(super) extent: VkExtent3D,
}

// Compile-time sanity check on VkPhysicalDeviceLimits layout (504 bytes on 64-bit).
#[cfg(target_pointer_width = "64")]
const _: () = assert!(std::mem::size_of::<VkPhysicalDeviceLimits>() == 504);

// --- Vulkan function pointer tables ---

pub(super) type PFN_vkGetInstanceProcAddr =
    unsafe extern "system" fn(VkInstance, *const c_char) -> *const c_void;
pub(super) type PFN_vkGetDeviceProcAddr = unsafe extern "system" fn(VkDevice, *const c_char) -> *const c_void;

#[allow(dead_code)]
pub(super) struct VkInstanceFns {
    pub(super) get_instance_proc_addr: PFN_vkGetInstanceProcAddr,
    pub(super) destroy_instance: Option<unsafe extern "system" fn(VkInstance, *const c_void)>,
    pub(super) get_physical_device_properties:
        unsafe extern "system" fn(VkPhysicalDevice, *mut VkPhysicalDeviceProperties),
    pub(super) get_physical_device_memory_properties:
        unsafe extern "system" fn(VkPhysicalDevice, *mut VkPhysicalDeviceMemoryProperties),
    pub(super) get_physical_device_format_properties:
        unsafe extern "system" fn(VkPhysicalDevice, u32, *mut VkFormatProperties),
    pub(super) get_physical_device_image_format_properties: Option<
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

pub(super) struct VkDeviceFns {
    pub(super) destroy_device: unsafe extern "system" fn(VkDevice, *const c_void),
    pub(super) queue_submit: unsafe extern "system" fn(VkQueue, u32, *const VkSubmitInfo, VkFence) -> VkResult,
    pub(super) queue_wait_idle: unsafe extern "system" fn(VkQueue) -> VkResult,

    pub(super) allocate_memory: unsafe extern "system" fn(
        VkDevice,
        *const VkMemoryAllocateInfo,
        *const c_void,
        *mut VkDeviceMemory,
    ) -> VkResult,
    pub(super) free_memory: unsafe extern "system" fn(VkDevice, VkDeviceMemory, *const c_void),
    pub(super) map_memory: unsafe extern "system" fn(
        VkDevice,
        VkDeviceMemory,
        VkDeviceSize,
        VkDeviceSize,
        VkFlags,
        *mut *mut c_void,
    ) -> VkResult,
    pub(super) unmap_memory: unsafe extern "system" fn(VkDevice, VkDeviceMemory),

    pub(super) create_buffer: unsafe extern "system" fn(
        VkDevice,
        *const VkBufferCreateInfo,
        *const c_void,
        *mut VkBuffer,
    ) -> VkResult,
    pub(super) destroy_buffer: unsafe extern "system" fn(VkDevice, VkBuffer, *const c_void),
    pub(super) get_buffer_memory_requirements:
        unsafe extern "system" fn(VkDevice, VkBuffer, *mut VkMemoryRequirements),
    pub(super) bind_buffer_memory:
        unsafe extern "system" fn(VkDevice, VkBuffer, VkDeviceMemory, VkDeviceSize) -> VkResult,

    pub(super) create_image: unsafe extern "system" fn(
        VkDevice,
        *const VkImageCreateInfo,
        *const c_void,
        *mut VkImage,
    ) -> VkResult,
    pub(super) destroy_image: unsafe extern "system" fn(VkDevice, VkImage, *const c_void),
    pub(super) get_image_memory_requirements:
        unsafe extern "system" fn(VkDevice, VkImage, *mut VkMemoryRequirements),
    pub(super) bind_image_memory:
        unsafe extern "system" fn(VkDevice, VkImage, VkDeviceMemory, VkDeviceSize) -> VkResult,

    pub(super) create_image_view: unsafe extern "system" fn(
        VkDevice,
        *const VkImageViewCreateInfo,
        *const c_void,
        *mut VkImageView,
    ) -> VkResult,
    pub(super) destroy_image_view: unsafe extern "system" fn(VkDevice, VkImageView, *const c_void),

    pub(super) create_sampler: unsafe extern "system" fn(
        VkDevice,
        *const VkSamplerCreateInfo,
        *const c_void,
        *mut VkSampler,
    ) -> VkResult,
    pub(super) destroy_sampler: unsafe extern "system" fn(VkDevice, VkSampler, *const c_void),

    pub(super) create_shader_module: unsafe extern "system" fn(
        VkDevice,
        *const VkShaderModuleCreateInfo,
        *const c_void,
        *mut VkShaderModule,
    ) -> VkResult,
    pub(super) destroy_shader_module: unsafe extern "system" fn(VkDevice, VkShaderModule, *const c_void),

    pub(super) create_descriptor_set_layout: unsafe extern "system" fn(
        VkDevice,
        *const VkDescriptorSetLayoutCreateInfo,
        *const c_void,
        *mut VkDescriptorSetLayout,
    ) -> VkResult,
    pub(super) destroy_descriptor_set_layout:
        unsafe extern "system" fn(VkDevice, VkDescriptorSetLayout, *const c_void),

    pub(super) create_descriptor_pool: unsafe extern "system" fn(
        VkDevice,
        *const VkDescriptorPoolCreateInfo,
        *const c_void,
        *mut VkDescriptorPool,
    ) -> VkResult,
    pub(super) destroy_descriptor_pool: unsafe extern "system" fn(VkDevice, VkDescriptorPool, *const c_void),
    pub(super) reset_descriptor_pool: unsafe extern "system" fn(VkDevice, VkDescriptorPool, VkFlags) -> VkResult,
    pub(super) allocate_descriptor_sets: unsafe extern "system" fn(
        VkDevice,
        *const VkDescriptorSetAllocateInfo,
        *mut VkDescriptorSet,
    ) -> VkResult,
    pub(super) update_descriptor_sets: unsafe extern "system" fn(
        VkDevice,
        u32,
        *const VkWriteDescriptorSet,
        u32,
        *const c_void,
    ),

    pub(super) create_pipeline_layout: unsafe extern "system" fn(
        VkDevice,
        *const VkPipelineLayoutCreateInfo,
        *const c_void,
        *mut VkPipelineLayout,
    ) -> VkResult,
    pub(super) destroy_pipeline_layout: unsafe extern "system" fn(VkDevice, VkPipelineLayout, *const c_void),

    pub(super) create_render_pass: unsafe extern "system" fn(
        VkDevice,
        *const VkRenderPassCreateInfo,
        *const c_void,
        *mut VkRenderPass,
    ) -> VkResult,
    pub(super) destroy_render_pass: unsafe extern "system" fn(VkDevice, VkRenderPass, *const c_void),

    pub(super) create_framebuffer: unsafe extern "system" fn(
        VkDevice,
        *const VkFramebufferCreateInfo,
        *const c_void,
        *mut VkFramebuffer,
    ) -> VkResult,
    pub(super) destroy_framebuffer: unsafe extern "system" fn(VkDevice, VkFramebuffer, *const c_void),

    pub(super) create_graphics_pipelines: unsafe extern "system" fn(
        VkDevice,
        VkPipelineCache,
        u32,
        *const VkGraphicsPipelineCreateInfo,
        *const c_void,
        *mut VkPipeline,
    ) -> VkResult,
    pub(super) destroy_pipeline: unsafe extern "system" fn(VkDevice, VkPipeline, *const c_void),

    pub(super) create_command_pool: unsafe extern "system" fn(
        VkDevice,
        *const VkCommandPoolCreateInfo,
        *const c_void,
        *mut VkCommandPool,
    ) -> VkResult,
    pub(super) destroy_command_pool: unsafe extern "system" fn(VkDevice, VkCommandPool, *const c_void),
    pub(super) reset_command_pool: unsafe extern "system" fn(VkDevice, VkCommandPool, VkFlags) -> VkResult,
    pub(super) allocate_command_buffers: unsafe extern "system" fn(
        VkDevice,
        *const VkCommandBufferAllocateInfo,
        *mut VkCommandBuffer,
    ) -> VkResult,
    pub(super) free_command_buffers:
        unsafe extern "system" fn(VkDevice, VkCommandPool, u32, *const VkCommandBuffer),
    pub(super) begin_command_buffer:
        unsafe extern "system" fn(VkCommandBuffer, *const VkCommandBufferBeginInfo) -> VkResult,
    pub(super) end_command_buffer: unsafe extern "system" fn(VkCommandBuffer) -> VkResult,

    pub(super) create_fence: unsafe extern "system" fn(
        VkDevice,
        *const VkFenceCreateInfo,
        *const c_void,
        *mut VkFence,
    ) -> VkResult,
    pub(super) destroy_fence: unsafe extern "system" fn(VkDevice, VkFence, *const c_void),
    pub(super) reset_fences: unsafe extern "system" fn(VkDevice, u32, *const VkFence) -> VkResult,
    pub(super) get_fence_status: unsafe extern "system" fn(VkDevice, VkFence) -> VkResult,
    pub(super) wait_for_fences:
        unsafe extern "system" fn(VkDevice, u32, *const VkFence, VkBool32, u64) -> VkResult,

    pub(super) cmd_pipeline_barrier: unsafe extern "system" fn(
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
    pub(super) cmd_begin_render_pass:
        unsafe extern "system" fn(VkCommandBuffer, *const VkRenderPassBeginInfo, u32),
    pub(super) cmd_end_render_pass: unsafe extern "system" fn(VkCommandBuffer),
    pub(super) cmd_clear_attachments: unsafe extern "system" fn(
        VkCommandBuffer,
        u32,
        *const VkClearAttachment,
        u32,
        *const VkClearRect,
    ),
    pub(super) cmd_clear_color_image: unsafe extern "system" fn(
        VkCommandBuffer,
        VkImage,
        u32,
        *const VkClearColorValue,
        u32,
        *const VkImageSubresourceRange,
    ),
    pub(super) cmd_bind_pipeline: unsafe extern "system" fn(VkCommandBuffer, u32, VkPipeline),
    pub(super) cmd_set_viewport: unsafe extern "system" fn(VkCommandBuffer, u32, u32, *const VkViewport),
    pub(super) cmd_set_scissor: unsafe extern "system" fn(VkCommandBuffer, u32, u32, *const VkRect2D),
    pub(super) cmd_bind_descriptor_sets: unsafe extern "system" fn(
        VkCommandBuffer,
        u32,
        VkPipelineLayout,
        u32,
        u32,
        *const VkDescriptorSet,
        u32,
        *const u32,
    ),
    pub(super) cmd_bind_vertex_buffers: unsafe extern "system" fn(
        VkCommandBuffer,
        u32,
        u32,
        *const VkBuffer,
        *const VkDeviceSize,
    ),
    pub(super) cmd_bind_index_buffer:
        unsafe extern "system" fn(VkCommandBuffer, VkBuffer, VkDeviceSize, u32),
    pub(super) cmd_draw: unsafe extern "system" fn(VkCommandBuffer, u32, u32, u32, u32),
    pub(super) cmd_draw_indexed: unsafe extern "system" fn(VkCommandBuffer, u32, u32, u32, i32, u32),
    pub(super) cmd_copy_buffer_to_image: unsafe extern "system" fn(
        VkCommandBuffer,
        VkBuffer,
        VkImage,
        u32,
        u32,
        *const VkBufferImageCopy,
    ),
    pub(super) cmd_copy_image_to_buffer: unsafe extern "system" fn(
        VkCommandBuffer,
        VkImage,
        u32,
        VkBuffer,
        u32,
        *const VkBufferImageCopy,
    ),
    pub(super) cmd_copy_image: unsafe extern "system" fn(
        VkCommandBuffer,
        VkImage,
        u32,
        VkImage,
        u32,
        u32,
        *const VkImageCopy,
    ),
    pub(super) cmd_resolve_image: unsafe extern "system" fn(
        VkCommandBuffer,
        VkImage,
        u32,
        VkImage,
        u32,
        u32,
        *const VkImageResolve,
    ),
}

pub(super) unsafe fn load_inst_sym<T>(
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

pub(super) unsafe fn load_dev_sym<T>(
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

// --- Helper functions ---

#[inline]
pub(super) fn align_up(value: usize, align: usize) -> usize {
    let a = align.max(1);
    (value + a - 1) & !(a - 1)
}

pub(super) fn cstr_from_buf(buf: &[c_char]) -> CString {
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

pub(super) fn layout_stage_and_access(layout: u32) -> (VkFlags, VkFlags) {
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
