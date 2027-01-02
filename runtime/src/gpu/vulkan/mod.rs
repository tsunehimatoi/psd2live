//! Native cross-platform Vulkan 1.1+ `GpuBackend` (`P2L_GPU_BACKEND_VULKAN`) with zero
//! external runtime crate dependencies, precompiled SPIR-V shaders, dynamic platform loader
//! discovery, and optional host `VkInstance`/`VkDevice`/`VkQueue` zero-copy sharing.

#![cfg(not(target_arch = "wasm32"))]
#![allow(non_snake_case, non_camel_case_types, clippy::too_many_arguments)]

mod pipeline;
mod render;
mod resources;
mod sys;
#[cfg(all(test, feature = "gpu-software"))]
mod tests;

use super::{
    area_to_clear, CullMode, FrameScratch, GpuBackend, HwBlend, LowOp, MaskSampling, MeshShaderMode,
    MipLevel, PassTarget, StencilMode, TargetInfo, TriSource, BACKEND_VULKAN, FILTER_ANISO_16X,
    FILTER_ANISO_4X, FILTER_ANISO_8X, FILTER_NEAREST, FILTER_TRILINEAR,
};
use pipeline::*;
use resources::*;
use std::collections::{HashMap, VecDeque};
use std::ffi::{c_char, c_void, CStr, CString};
use std::ptr;
use sys::*;

/// Public C ABI initialization descriptor for `p2l_gpu_create_vulkan`.
pub use super::VulkanInit;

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

    pub(super) unsafe fn init_shared_resources(&mut self) -> Result<(), String> {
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


    #[inline]
    pub(super) fn note_vk_result(&mut self, res: VkResult) -> VkResult {
        if res == VK_ERROR_DEVICE_LOST {
            self.device_lost = true;
        }
        res
    }

    #[inline]
    pub(super) fn check_vk(&mut self, res: VkResult) -> bool {
        self.note_vk_result(res) == VK_SUCCESS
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

    #[inline]
    fn backend_kind(&self) -> i32 {
        BACKEND_VULKAN
    }

    #[inline]
    fn adapter_name_cstr(&self) -> &CStr {
        &self.adapter_name
    }

    fn upload_texture(&mut self, mips: &[MipLevel<'_>], filtering: i32) -> Option<u32> {
        self.upload_texture_impl(mips, filtering)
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
        self.update_texture_impl(tex_id, x, y, w, h, bgra_premul)
    }

    fn set_texture_filtering(&mut self, tex_id: u32, filtering: i32) -> bool {
        self.set_texture_filtering_impl(tex_id, filtering)
    }

    fn free_texture(&mut self, tex_id: u32) {
        self.free_texture_impl(tex_id);
    }

    fn sync_mesh(
        &mut self,
        mesh_id: u32,
        positions: Option<&[f32]>,
        uvs: Option<&[f32]>,
        indices: Option<&[u32]>,
    ) -> bool {
        self.sync_mesh_impl(mesh_id, positions, uvs, indices)
    }

    fn free_mesh(&mut self, mesh_id: u32) {
        self.free_mesh_impl(mesh_id);
    }

    fn create_target(&mut self) -> Option<Self::Target> {
        self.create_target_impl()
    }

    fn ensure_target(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        samples: u32,
        scale: u32,
    ) -> Option<TargetInfo> {
        self.ensure_target_impl(target, width, height, samples, scale)
    }

    fn notify_target_state(&mut self, target: &mut Self::Target, native_state: u32) {
        self.notify_target_state_impl(target, native_state);
    }

    fn read_target_pixels(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        out_rgba: &mut [u8],
    ) -> bool {
        self.read_target_pixels_impl(target, width, height, out_rgba)
    }

    fn destroy_target(&mut self, target: Self::Target) {
        self.destroy_target_impl(target);
    }

    fn execute_frame(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        scratch: &FrameScratch,
        ops: &[LowOp],
    ) -> bool {
        self.execute_frame_impl(target, width, height, scratch, ops)
    }
}
