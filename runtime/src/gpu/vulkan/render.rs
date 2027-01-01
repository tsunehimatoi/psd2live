//! Command buffer recording, image layout transitions, MSAA clearing,
//! and full-frame offscreen/masked/composite GPU execution.

use super::*;

impl VulkanBackend {
    pub(super) unsafe fn cmd_transition_image(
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

    pub(super) unsafe fn transition_alloc(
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

    /// (when its layout is `VK_IMAGE_LAYOUT_UNDEFINED`) so partial sub-rect clears never expose
    /// uninitialized VRAM.
    pub(super) unsafe fn ensure_color_attachment_ready(&self, cmd: VkCommandBuffer, img: &mut VkImageAlloc) {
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
    pub(super) unsafe fn clear_fresh_msaa_target(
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

    pub(super) fn execute_frame_impl(
        &mut self,
        target: &mut VulkanTarget,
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
