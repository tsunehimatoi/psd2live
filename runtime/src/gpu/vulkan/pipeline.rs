//! Embedded SPIR-V shader modules, render pass and pipeline state caching,
//! sampler selection, dynamic descriptor pool management, and per-frame staging.

use super::*;

// --- Embedded precompiled SPIR-V 1.0 binaries (compiled offline from `p2l_vulkan.wgsl`) ---

pub(super) static SPV_MESH_VS: &[u8] = include_bytes!("../spirv/p2l_mesh_vs.spv");
pub(super) static SPV_MESH_FS: &[u8] = include_bytes!("../spirv/p2l_mesh_fs.spv");
pub(super) static SPV_FULLSCREEN_VS: &[u8] = include_bytes!("../spirv/p2l_fullscreen_vs.spv");
pub(super) static SPV_COMPOSITE_FS: &[u8] = include_bytes!("../spirv/p2l_composite_fs.spv");
pub(super) static SPV_DOWNSAMPLE_FS: &[u8] = include_bytes!("../spirv/p2l_downsample_fs.spv");

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub(super) struct RenderPassKey {
    pub(super) samples: u8,
    pub(super) has_stencil: bool,
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub(super) struct PsoKey {
    /// 0 = mesh, 1 = composite, 2 = line, 3 = point, 4 = downsample
    pub(super) program: u8,
    pub(super) samples: u8,
    pub(super) has_stencil: bool,
    /// 0 = replace, 1 = source over, 2 = cubism add, 3 = cubism multiply
    pub(super) blend: u8,
    /// 0 = none, 1 = back (ccw front), 2 = front (cw front)
    pub(super) cull: u8,
    /// 0 = disabled, 1 = write 1, 2 = eq 1, 3 = invert even-odd, 4 = cover != 0 & zero, 5 = once eq 0 incr
    pub(super) stencil: u8,
    pub(super) color_write: bool,
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub(super) struct DescKey {
    pub(super) ubo_buf: VkBuffer,
    pub(super) tex0: VkImageView,
    pub(super) tex1: VkImageView,
    pub(super) tex2: VkImageView,
    pub(super) samp0: VkSampler,
}

pub(super) const HOST_SLAB_SIZE: u64 = 8 * 1024 * 1024;
pub(super) const HOST_SLAB_MAX_ALLOC: u64 = 4 * 1024 * 1024;


impl VulkanBackend {
    pub(super) unsafe fn create_shader_module(&self, bytes: &[u8]) -> Result<VkShaderModule, String> {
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

    pub(super) unsafe fn create_descriptor_pool_chunk(&self) -> Result<VkDescriptorPool, String> {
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


    pub(super) unsafe fn render_pass_for(&mut self, key: RenderPassKey) -> Option<VkRenderPass> {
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

    pub(super) unsafe fn create_fb(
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

    pub(super) unsafe fn pipeline_for(&mut self, key: PsoKey) -> Option<VkPipeline> {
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
                _ => VkStencilOpState {
                    failOp: VK_STENCIL_OP_KEEP,
                    passOp: VK_STENCIL_OP_KEEP,
                    depthFailOp: VK_STENCIL_OP_KEEP,
                    compareOp: VK_COMPARE_OP_EQUAL,
                    compareMask: 0xff,
                    writeMask: 0x00,
                    reference: 1,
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

    pub(super) unsafe fn supports_msaa(&self, samples: u32) -> bool {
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
    pub(super) fn sampler_for(&self, tex: &VkTextureEntry, nearest_mag: bool) -> VkSampler {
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


    // --- Per-frame staging helpers ---

    pub(super) unsafe fn stage_uniform(&mut self, slot_idx: usize, uni: &ShaderUniforms) -> Option<(VkBuffer, u32)> {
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

    pub(super) unsafe fn stage_transient_bytes(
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

    pub(super) unsafe fn get_or_alloc_desc_set(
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
}
