//! Vulkan memory slab sub-allocation, buffer/image lifecycle, async mip uploads,
//! deferred retirement reclamation, textures, meshes, and render target management.

use super::*;

// --- Shared 144-byte uniform buffer layout (matches `p2l_vulkan.wgsl`) ---

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct ShaderUniforms {
    pub(super) v0: [f32; 4],
    pub(super) v1: [f32; 4],
    pub(super) v2: [f32; 4],
    pub(super) v3: [f32; 4],
    pub(super) v4: [f32; 4],
    pub(super) i5: [i32; 4],
    pub(super) v6: [f32; 4],
    pub(super) v7: [f32; 4],
    pub(super) v8: [f32; 4],
}

const _: () = assert!(std::mem::size_of::<ShaderUniforms>() == 144);


// --- Internal GPU resource structs ---

pub(super) const MAX_FRAMES_IN_FLIGHT: usize = 3;
pub(super) const DESC_POOL_MAX_SETS: u32 = 512;

#[derive(Clone, Copy, Default)]
pub(super) struct HostMemHandle {
    /// `Some((slab_id, offset, size))` if sub-allocated from `HostSlabPool`,
    /// `None` if backed by a dedicated `VkDeviceMemory` allocation in `memory`.
    pub(super) slab: Option<(usize, u64, u64)>,
    pub(super) memory: VkDeviceMemory,
}

impl HostMemHandle {
    #[inline]
    fn is_valid(&self) -> bool {
        self.slab.is_some() || self.memory != 0
    }
}

pub(super) struct HostSlab {
    pub(super) mem_type_idx: u32,
    pub(super) memory: VkDeviceMemory,
    pub(super) size: u64,
    pub(super) mapped: *mut u8,
    /// Disjoint free byte ranges `(offset, len)` kept sorted by `offset` and coalesced.
    pub(super) free_spans: Vec<(u64, u64)>,
}

#[derive(Default)]
pub(super) struct HostSlabPool {
    pub(super) slabs: Vec<Option<HostSlab>>,
}

#[inline]
pub(super) fn align_up_u64(value: u64, align: u64) -> Option<u64> {
    let a = align.max(1);
    let rem = value % a;
    if rem == 0 {
        Some(value)
    } else {
        value.checked_add(a - rem)
    }
}

impl HostSlabPool {
    pub(super) unsafe fn alloc(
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

    pub(super) fn try_alloc_in_slab(slab: &mut HostSlab, size: u64, align: u64) -> Option<(u64, u64)> {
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

    pub(super) unsafe fn free(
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

    pub(super) unsafe fn destroy_all(&mut self, dev: VkDevice, dev_fns: &VkDeviceFns) {
        for slab in self.slabs.drain(..).flatten() {
            if slab.memory != 0 {
                (dev_fns.unmap_memory)(dev, slab.memory);
                (dev_fns.free_memory)(dev, slab.memory, ptr::null());
            }
        }
    }

    #[cfg(all(test, feature = "gpu-software"))]
    pub(super) fn active_slab_count(&self) -> usize {
        self.slabs.iter().filter(|s| s.is_some()).count()
    }
}

pub(super) struct VkBufferAlloc {
    pub(super) buffer: VkBuffer,
    pub(super) mem: HostMemHandle,
    pub(super) capacity: usize,
    pub(super) mapped: *mut u8,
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

pub(super) struct VkImageAlloc {
    pub(super) image: VkImage,
    pub(super) memory: VkDeviceMemory,
    pub(super) view: VkImageView,
    pub(super) width: u32,
    pub(super) height: u32,
    pub(super) mip_levels: u32,
    pub(super) samples: u32,
    pub(super) layout: u32,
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

pub(super) struct VkTextureEntry {
    pub(super) img: VkImageAlloc,
    pub(super) filtering: i32,
}

#[derive(Default)]
pub(super) struct VkMeshEntry {
    pub(super) pos: VkBufferAlloc,
    pub(super) uv: VkBufferAlloc,
    pub(super) idx: VkBufferAlloc,
    pub(super) idx_count: u32,
    pub(super) last_draw_seq: u64,
}

pub(super) struct VkOffscreen {
    pub(super) color: VkImageAlloc,
    pub(super) stencil: Option<VkImageAlloc>,
    pub(super) fb: VkFramebuffer,
    pub(super) width: u32,
    pub(super) height: u32,
}

pub(super) enum RetiredResource {
    Buffer(VkBuffer, HostMemHandle),
    Image(VkImage, VkDeviceMemory, VkImageView),
    Framebuffer(VkFramebuffer),
}

pub(super) struct PendingUpload {
    pub(super) fence: VkFence,
    pub(super) cmd_buf: VkCommandBuffer,
    pub(super) staging_buf: VkBuffer,
    pub(super) staging_mem: HostMemHandle,
    pub(super) seq: u64,
}

pub(super) struct FrameSlot {
    pub(super) cmd_pool: VkCommandPool,
    pub(super) cmd_buf: VkCommandBuffer,
    pub(super) fence: VkFence,
    pub(super) submitted: bool,
    pub(super) submit_seq: u64,
    pub(super) desc_pools: Vec<VkDescriptorPool>,
    pub(super) active_desc_pool: usize,
    pub(super) desc_cache: HashMap<DescKey, VkDescriptorSet>,
    pub(super) ubo_buf: VkBufferAlloc,
    pub(super) ubo_cursor: usize,
    pub(super) vtx_buf: VkBufferAlloc,
    pub(super) vtx_cursor: usize,
    pub(super) old_buffers: Vec<(VkBuffer, HostMemHandle)>,
}

pub(super) fn bgra_to_rgba_in_place(pixels: &mut [u8]) {
    for px in pixels.chunks_exact_mut(4) {
        px.swap(0, 2);
    }
}

pub(super) fn rgba_from_bgra_copy(src_bgra: &[u8], dst_rgba: &mut [u8]) {
    for (s, d) in src_bgra.chunks_exact(4).zip(dst_rgba.chunks_exact_mut(4)) {
        d[0] = s[2];
        d[1] = s[1];
        d[2] = s[0];
        d[3] = s[3];
    }
}

impl VulkanBackend {
    pub(super) fn find_memory_type(&self, type_bits: u32, required: VkFlags, preferred: VkFlags) -> Option<u32> {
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


    pub(super) unsafe fn create_host_buffer_with_pref(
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

    pub(super) unsafe fn create_host_buffer(&mut self, size: usize, usage: VkFlags) -> Option<VkBufferAlloc> {
        self.create_host_buffer_with_pref(size, usage, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, true)
    }

    pub(super) unsafe fn create_staging_buffer(&mut self, size: usize) -> Option<VkBufferAlloc> {
        // Keep transient texture upload staging buffers in system RAM rather than burning limited
        // discrete-GPU PCIe BAR (DEVICE_LOCAL | HOST_VISIBLE) space.
        self.create_host_buffer_with_pref(size, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, 0, true)
    }

    pub(super) unsafe fn create_readback_buffer(&mut self, size: usize) -> Option<VkBufferAlloc> {
        self.create_host_buffer_with_pref(
            size,
            VK_BUFFER_USAGE_TRANSFER_DST_BIT,
            VK_MEMORY_PROPERTY_HOST_CACHED_BIT,
            false,
        )
    }

    pub(super) unsafe fn destroy_buffer_handle(&mut self, buffer: VkBuffer, mem: HostMemHandle) {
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

    pub(super) unsafe fn destroy_buffer_alloc(&mut self, buf: &mut VkBufferAlloc) {
        if buf.mem.slab.is_none() && buf.mem.memory != 0 && !buf.mapped.is_null() {
            (self.dev_fns.unmap_memory)(self.device, buf.mem.memory);
        }
        buf.mapped = ptr::null_mut();
        let b = std::mem::replace(&mut buf.buffer, 0);
        let m = std::mem::take(&mut buf.mem);
        buf.capacity = 0;
        self.destroy_buffer_handle(b, m);
    }

    pub(super) unsafe fn create_image_alloc(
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

    pub(super) unsafe fn destroy_image_alloc(&self, img: &mut VkImageAlloc) {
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


    pub(super) unsafe fn destroy_retired(&mut self, res: RetiredResource) {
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

    pub(super) fn recompute_completed_seq(&mut self) {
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

    pub(super) unsafe fn reclaim_completed(&mut self) {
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

    pub(super) fn pending_retire_seq(&self) -> u64 {
        self.next_seq.saturating_sub(1)
    }

    pub(super) fn retire_image_alloc(&mut self, img: VkImageAlloc, seq: u64) {
        if img.image != 0 || img.memory != 0 || img.view != 0 {
            self.retired
                .push_back((seq, RetiredResource::Image(img.image, img.memory, img.view)));
        }
    }

    pub(super) fn retire_buffer_alloc(&mut self, mut buf: VkBufferAlloc, seq: u64) {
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

    pub(super) fn retire_fb(&mut self, fb: VkFramebuffer, seq: u64) {
        if fb != 0 {
            self.retired.push_back((seq, RetiredResource::Framebuffer(fb)));
        }
    }

    pub(super) fn retire_offscreen(&mut self, off: VkOffscreen, seq: u64) {
        self.retire_fb(off.fb, seq);
        self.retire_image_alloc(off.color, seq);
        if let Some(st) = off.stencil {
            self.retire_image_alloc(st, seq);
        }
    }

    pub(super) unsafe fn wait_all_in_flight(&mut self) {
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

    pub(super) unsafe fn alloc_upload_cmd_and_fence(&self) -> Option<(VkCommandBuffer, VkFence)> {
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

    pub(super) unsafe fn upload_image_mips_async(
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

    pub(super) unsafe fn upload_image_mips_sync(&mut self, img: &mut VkImageAlloc, mips: &[MipLevel<'_>]) -> bool {
        self.upload_image_mips_async(img, mips, true)
    }

    pub(super) unsafe fn make_offscreen(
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

    pub(super) unsafe fn ensure_snapshot(&mut self, w: u32, h: u32) -> Option<VkImageView> {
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

    pub(super) unsafe fn release_target_resources(&mut self, target: &mut VulkanTarget) {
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


    pub(super) fn upload_texture_impl(&mut self, mips: &[MipLevel<'_>], filtering: i32) -> Option<u32> {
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

    pub(super) fn update_texture_impl(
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

    pub(super) fn set_texture_filtering_impl(&mut self, tex_id: u32, filtering: i32) -> bool {
        let Some(te) = self.textures.get_mut(&tex_id) else {
            return false;
        };
        te.filtering = filtering;
        true
    }

    pub(super) fn free_texture_impl(&mut self, tex_id: u32) {
        if let Some(te) = self.textures.remove(&tex_id) {
            let seq = self.pending_retire_seq();
            self.retire_image_alloc(te.img, seq);
        }
    }

    pub(super) fn sync_mesh_impl(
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

    pub(super) fn free_mesh_impl(&mut self, mesh_id: u32) {
        if let Some(m) = self.meshes.remove(&mesh_id) {
            let seq = m.last_draw_seq;
            self.retire_buffer_alloc(m.pos, seq);
            self.retire_buffer_alloc(m.uv, seq);
            self.retire_buffer_alloc(m.idx, seq);
        }
    }

    pub(super) fn create_target_impl(&mut self) -> Option<VulkanTarget> {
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

    pub(super) fn ensure_target_impl(
        &mut self,
        target: &mut VulkanTarget,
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

    pub(super) fn notify_target_state_impl(&mut self, target: &mut VulkanTarget, native_state: u32) {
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

    pub(super) fn read_target_pixels_impl(
        &mut self,
        target: &mut VulkanTarget,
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

    pub(super) fn destroy_target_impl(&mut self, mut target: VulkanTarget) {
        unsafe { self.release_target_resources(&mut target) };
    }
}
