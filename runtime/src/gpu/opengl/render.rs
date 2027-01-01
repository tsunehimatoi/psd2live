//! OpenGL resource lifecycle helpers, pipeline state helpers, and `GpuBackend` frame execution.

use super::state::*;
use super::sys::*;
use super::OpenGlBackend;
use crate::gpu::{
    CullMode, FrameScratch, GpuBackend, HwBlend, LowOp, MaskSampling, MeshShaderMode, MipLevel,
    PassTarget, StencilMode, TargetInfo, TriSource, BACKEND_OPENGL, FILTER_ANISO_16X,
    FILTER_ANISO_4X, FILTER_ANISO_8X, FILTER_NEAREST, FILTER_TRILINEAR,
};
use std::ffi::{c_void, CStr};
use std::ptr;

impl OpenGlBackend {
    #[inline]
    fn sampler_for(&self, tex: &GlTextureEntry, nearest_mag: bool) -> GLuint {
        if nearest_mag || tex.filtering == FILTER_NEAREST {
            self.sampler_nearest
        } else if !tex.mipmapped || tex.filtering < FILTER_TRILINEAR {
            self.sampler_bilinear
        } else if tex.filtering >= FILTER_ANISO_16X {
            self.sampler_aniso16
        } else if tex.filtering >= FILTER_ANISO_8X {
            self.sampler_aniso8
        } else if tex.filtering >= FILTER_ANISO_4X {
            self.sampler_aniso4
        } else {
            self.sampler_trilinear
        }
    }

    pub(super) unsafe fn destroy_offscreen(&self, off: GlOffscreen) {
        if off.fbo != 0 {
            (self.gl.glDeleteFramebuffers)(1, &off.fbo);
        }
        if off.color_tex != 0 {
            (self.gl.glDeleteTextures)(1, &off.color_tex);
        }
        if off.ds_rbo != 0 {
            (self.gl.glDeleteRenderbuffers)(1, &off.ds_rbo);
        }
    }

    unsafe fn create_offscreen(&self, width: u32, height: u32, with_stencil: bool) -> Option<GlOffscreen> {
        let w = width.max(64);
        let h = height.max(64);
        if w > self.max_texture_size || h > self.max_texture_size {
            return None;
        }
        let mut fbo: GLuint = 0;
        (self.gl.glGenFramebuffers)(1, &mut fbo);
        let color_tex = create_rgba8_texture(&self.gl, w, h);
        if fbo == 0 || color_tex == 0 {
            if fbo != 0 {
                (self.gl.glDeleteFramebuffers)(1, &fbo);
            }
            if color_tex != 0 {
                (self.gl.glDeleteTextures)(1, &color_tex);
            }
            return None;
        }

        (self.gl.glBindFramebuffer)(GL_FRAMEBUFFER, fbo);
        (self.gl.glFramebufferTexture2D)(
            GL_FRAMEBUFFER,
            GL_COLOR_ATTACHMENT0,
            GL_TEXTURE_2D,
            color_tex,
            0,
        );

        let mut ds_rbo: GLuint = 0;
        if with_stencil {
            (self.gl.glGenRenderbuffers)(1, &mut ds_rbo);
            if ds_rbo == 0 {
                self.destroy_offscreen(GlOffscreen {
                    fbo,
                    color_tex,
                    ds_rbo: 0,
                    width: w,
                    height: h,
                    has_stencil: false,
                });
                return None;
            }
            (self.gl.glBindRenderbuffer)(GL_RENDERBUFFER, ds_rbo);
            (self.gl.glRenderbufferStorage)(
                GL_RENDERBUFFER,
                GL_DEPTH24_STENCIL8,
                w as GLsizei,
                h as GLsizei,
            );
            (self.gl.glFramebufferRenderbuffer)(
                GL_FRAMEBUFFER,
                GL_DEPTH_STENCIL_ATTACHMENT,
                GL_RENDERBUFFER,
                ds_rbo,
            );
            (self.gl.glBindRenderbuffer)(GL_RENDERBUFFER, 0);
        }

        let status = (self.gl.glCheckFramebufferStatus)(GL_FRAMEBUFFER);
        if status != GL_FRAMEBUFFER_COMPLETE {
            self.destroy_offscreen(GlOffscreen {
                fbo,
                color_tex,
                ds_rbo,
                width: w,
                height: h,
                has_stencil: with_stencil,
            });
            return None;
        }
        Some(GlOffscreen {
            fbo,
            color_tex,
            ds_rbo,
            width: w,
            height: h,
            has_stencil: with_stencil,
        })
    }

    unsafe fn ensure_offscreen_slot(
        &self,
        slot: &mut Option<GlOffscreen>,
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
            if let Some(old) = slot.take() {
                self.destroy_offscreen(old);
            }
            *slot = self.create_offscreen(nw, nh, with_stencil);
            slot.is_some()
        } else {
            *slot = self.create_offscreen(w.max(64), h.max(64), with_stencil);
            slot.is_some()
        }
    }

    unsafe fn ensure_layer(&mut self, depth: usize, w: u32, h: u32) -> bool {
        while self.layers.len() <= depth {
            let Some(off) = self.create_offscreen(w.max(64), h.max(64), true) else {
                return false;
            };
            self.layers.push(off);
        }
        if self.layers[depth].width < w || self.layers[depth].height < h {
            let nw = w.max(self.layers[depth].width).max(64);
            let nh = h.max(self.layers[depth].height).max(64);
            let Some(new_off) = self.create_offscreen(nw, nh, true) else {
                return false;
            };
            let old = std::mem::replace(&mut self.layers[depth], new_off);
            self.destroy_offscreen(old);
        }
        true
    }

    unsafe fn release_target_resources(&self, target: &mut OpenGlTarget) {
        if target.resolve_fbo != 0 {
            (self.gl.glDeleteFramebuffers)(1, &target.resolve_fbo);
            target.resolve_fbo = 0;
        }
        if target.resolve_tex != 0 {
            (self.gl.glDeleteTextures)(1, &target.resolve_tex);
            target.resolve_tex = 0;
        }
        if target.msaa_fbo != 0 {
            (self.gl.glDeleteFramebuffers)(1, &target.msaa_fbo);
            target.msaa_fbo = 0;
        }
        if target.msaa_color_rbo != 0 {
            (self.gl.glDeleteRenderbuffers)(1, &target.msaa_color_rbo);
            target.msaa_color_rbo = 0;
        }
        if target.ssaa_fbo != 0 {
            (self.gl.glDeleteFramebuffers)(1, &target.ssaa_fbo);
            target.ssaa_fbo = 0;
        }
        if target.ssaa_color_tex != 0 {
            (self.gl.glDeleteTextures)(1, &target.ssaa_color_tex);
            target.ssaa_color_tex = 0;
        }
        if target.ds_rbo != 0 {
            (self.gl.glDeleteRenderbuffers)(1, &target.ds_rbo);
            target.ds_rbo = 0;
        }
        target.capacity_width = 0;
        target.capacity_height = 0;
        target.effective_samples = 1;
        target.effective_scale = 1;
    }

    unsafe fn apply_blend(&self, blend: Option<HwBlend>) {
        let gl = &self.gl;
        match blend {
            None => (gl.glDisable)(GL_BLEND),
            Some(HwBlend::SourceOver) => {
                (gl.glEnable)(GL_BLEND);
                (gl.glBlendEquationSeparate)(GL_FUNC_ADD, GL_FUNC_ADD);
                (gl.glBlendFuncSeparate)(
                    GL_ONE,
                    GL_ONE_MINUS_SRC_ALPHA,
                    GL_ONE,
                    GL_ONE_MINUS_SRC_ALPHA,
                );
            }
            Some(HwBlend::CubismAdd) => {
                (gl.glEnable)(GL_BLEND);
                (gl.glBlendEquationSeparate)(GL_FUNC_ADD, GL_FUNC_ADD);
                (gl.glBlendFuncSeparate)(GL_ONE, GL_ONE, GL_ZERO, GL_ONE);
            }
            Some(HwBlend::CubismMultiply) => {
                (gl.glEnable)(GL_BLEND);
                (gl.glBlendEquationSeparate)(GL_FUNC_ADD, GL_FUNC_ADD);
                (gl.glBlendFuncSeparate)(GL_DST_COLOR, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);
            }
        }
    }

    unsafe fn apply_cull(&self, cull: CullMode) {
        let gl = &self.gl;
        // Because our vertex shader maps canvas y-down directly into FBO window y,
        // canvas `area < 0` corresponds to `GL_CW` and `area > 0` corresponds to `GL_CCW`.
        // Setting `glFrontFace(GL_CW)` makes `BackCcwFront` cull `GL_BACK` (`area > 0`)
        // and `FrontCwFront` cull `GL_FRONT` (`area < 0`), matching `software.rs`.
        match cull {
            CullMode::None => (gl.glDisable)(GL_CULL_FACE),
            CullMode::BackCcwFront => {
                (gl.glEnable)(GL_CULL_FACE);
                (gl.glFrontFace)(GL_CW);
                (gl.glCullFace)(GL_BACK);
            }
            CullMode::FrontCwFront => {
                (gl.glEnable)(GL_CULL_FACE);
                (gl.glFrontFace)(GL_CW);
                (gl.glCullFace)(GL_FRONT);
            }
        }
    }

    unsafe fn apply_stencil(&self, mode: StencilMode, has_stencil: bool) {
        let gl = &self.gl;
        if !has_stencil {
            (gl.glDisable)(GL_STENCIL_TEST);
            return;
        }
        match mode {
            StencilMode::Disabled => (gl.glDisable)(GL_STENCIL_TEST),
            StencilMode::WriteOne => {
                (gl.glEnable)(GL_STENCIL_TEST);
                (gl.glStencilFunc)(GL_ALWAYS, 1, 0xFF);
                (gl.glStencilMask)(0xFF);
                (gl.glStencilOp)(GL_KEEP, GL_KEEP, GL_REPLACE);
            }
            StencilMode::TestEqualOne => {
                (gl.glEnable)(GL_STENCIL_TEST);
                (gl.glStencilFunc)(GL_EQUAL, 1, 0xFF);
                (gl.glStencilMask)(0x00);
                (gl.glStencilOp)(GL_KEEP, GL_KEEP, GL_KEEP);
            }
        }
    }
}

impl GpuBackend for OpenGlBackend {
    type Target = OpenGlTarget;

    fn backend_kind(&self) -> i32 {
        BACKEND_OPENGL
    }

    fn adapter_name_cstr(&self) -> &CStr {
        &self.adapter_name
    }

    fn upload_texture(&mut self, mips: &[MipLevel<'_>], filtering: i32) -> Option<u32> {
        let first = mips.first()?;
        if first.width == 0
            || first.height == 0
            || first.width > self.max_texture_size
            || first.height > self.max_texture_size
        {
            return None;
        }
        let next_id = self.next_tex_id.checked_add(1)?;
        for m in mips {
            if m.width == 0
                || m.height == 0
                || m.width > self.max_texture_size
                || m.height > self.max_texture_size
            {
                return None;
            }
            let needed = (m.width as usize)
                .checked_mul(m.height as usize)?
                .checked_mul(4)?;
            if m.bgra_premul.len() < needed {
                return None;
            }
        }
        unsafe {
            let _guard = TexUploadGuard::save(self.gl);
            let mut tex: GLuint = 0;
            (self.gl.glGenTextures)(1, &mut tex);
            if tex == 0 {
                return None;
            }
            (self.gl.glBindTexture)(GL_TEXTURE_2D, tex);
            (self.gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE as GLint);
            (self.gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE as GLint);
            (self.gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_BASE_LEVEL, 0);
            (self.gl.glTexParameteri)(
                GL_TEXTURE_2D,
                GL_TEXTURE_MAX_LEVEL,
                (mips.len().saturating_sub(1)) as GLint,
            );
            let mipmapped = mips.len() > 1;
            let min_f = if filtering == FILTER_NEAREST {
                GL_NEAREST
            } else if mipmapped && filtering >= FILTER_TRILINEAR {
                GL_LINEAR_MIPMAP_LINEAR
            } else {
                GL_LINEAR
            };
            let mag_f = if filtering == FILTER_NEAREST {
                GL_NEAREST
            } else {
                GL_LINEAR
            };
            (self.gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, min_f as GLint);
            (self.gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, mag_f as GLint);

            for (level, m) in mips.iter().enumerate() {
                let needed = (m.width as usize) * (m.height as usize) * 4;
                let rgba = bgra_to_rgba_into(&m.bgra_premul[..needed], &mut self.upload_scratch);
                (self.gl.glTexImage2D)(
                    GL_TEXTURE_2D,
                    level as GLint,
                    GL_RGBA8 as GLint,
                    m.width as GLsizei,
                    m.height as GLsizei,
                    0,
                    GL_RGBA,
                    GL_UNSIGNED_BYTE,
                    rgba.as_ptr() as *const c_void,
                );
            }

            let id = self.next_tex_id;
            self.next_tex_id = next_id;
            self.textures.insert(
                id,
                GlTextureEntry {
                    tex,
                    width: first.width,
                    height: first.height,
                    mipmapped,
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
        let Some(entry) = self.textures.get(&tex_id) else {
            return false;
        };
        if w == 0 || h == 0 || x.saturating_add(w) > entry.width || y.saturating_add(h) > entry.height {
            return false;
        }
        let Some(needed) = (w as usize).checked_mul(h as usize).and_then(|p| p.checked_mul(4)) else {
            return false;
        };
        if bgra_premul.len() < needed {
            return false;
        }
        let gl_tex = entry.tex;
        unsafe {
            let _guard = TexUploadGuard::save(self.gl);
            let rgba = bgra_to_rgba_into(&bgra_premul[..needed], &mut self.upload_scratch);
            (self.gl.glBindTexture)(GL_TEXTURE_2D, gl_tex);
            (self.gl.glTexSubImage2D)(
                GL_TEXTURE_2D,
                0,
                x as GLint,
                y as GLint,
                w as GLsizei,
                h as GLsizei,
                GL_RGBA,
                GL_UNSIGNED_BYTE,
                rgba.as_ptr() as *const c_void,
            );
        }
        true
    }

    fn set_texture_filtering(&mut self, tex_id: u32, filtering: i32) -> bool {
        let Some(entry) = self.textures.get_mut(&tex_id) else {
            return false;
        };
        entry.filtering = filtering;
        true
    }

    fn free_texture(&mut self, tex_id: u32) {
        if let Some(entry) = self.textures.remove(&tex_id) {
            if entry.tex != 0 {
                unsafe { (self.gl.glDeleteTextures)(1, &entry.tex) };
            }
        }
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
            let _guard = BufferStateGuard::save(self.gl);
            let gl = &self.gl;
            let entry = self.meshes.entry(mesh_id).or_insert_with(|| {
                let mut vao: GLuint = 0;
                (gl.glGenVertexArrays)(1, &mut vao);
                let mut bufs = [0u32; 3];
                (gl.glGenBuffers)(3, bufs.as_mut_ptr());
                let [pos_vbo, uv_vbo, idx_ibo] = bufs;
                (gl.glBindVertexArray)(vao);
                (gl.glBindBuffer)(GL_ARRAY_BUFFER, pos_vbo);
                (gl.glEnableVertexAttribArray)(0);
                (gl.glVertexAttribPointer)(0, 2, GL_FLOAT, 0, 8, ptr::null());
                (gl.glBindBuffer)(GL_ARRAY_BUFFER, uv_vbo);
                (gl.glVertexAttribPointer)(1, 2, GL_FLOAT, 0, 8, ptr::null());
                (gl.glDisableVertexAttribArray)(1);
                (gl.glBindBuffer)(GL_ELEMENT_ARRAY_BUFFER, idx_ibo);
                GlMesh {
                    vao,
                    pos_vbo,
                    uv_vbo,
                    idx_ibo,
                    pos_count: 0,
                    uv_count: 0,
                    idx_count: 0,
                }
            });

            if let Some(p) = positions {
                (gl.glBindBuffer)(GL_ARRAY_BUFFER, entry.pos_vbo);
                let byte_len = std::mem::size_of_val(p) as GLsizeiptr;
                (gl.glBufferData)(
                    GL_ARRAY_BUFFER,
                    byte_len,
                    if byte_len > 0 {
                        p.as_ptr() as *const c_void
                    } else {
                        ptr::null()
                    },
                    GL_DYNAMIC_DRAW,
                );
                entry.pos_count = (p.len() / 2) as u32;
            }
            if let Some(u) = uvs {
                (gl.glBindBuffer)(GL_ARRAY_BUFFER, entry.uv_vbo);
                let byte_len = std::mem::size_of_val(u) as GLsizeiptr;
                (gl.glBufferData)(
                    GL_ARRAY_BUFFER,
                    byte_len,
                    if byte_len > 0 {
                        u.as_ptr() as *const c_void
                    } else {
                        ptr::null()
                    },
                    GL_DYNAMIC_DRAW,
                );
                entry.uv_count = (u.len() / 2) as u32;
                (gl.glBindVertexArray)(entry.vao);
                if entry.uv_count > 0 {
                    (gl.glEnableVertexAttribArray)(1);
                } else {
                    (gl.glDisableVertexAttribArray)(1);
                }
            }
            if let Some(idx) = indices {
                // Bind the mesh's own VAO so `GL_ELEMENT_ARRAY_BUFFER` binding is valid in Core profile
                // and updates this mesh's VAO without mutating any host VAO!
                (gl.glBindVertexArray)(entry.vao);
                (gl.glBindBuffer)(GL_ELEMENT_ARRAY_BUFFER, entry.idx_ibo);
                let byte_len = std::mem::size_of_val(idx) as GLsizeiptr;
                (gl.glBufferData)(
                    GL_ELEMENT_ARRAY_BUFFER,
                    byte_len,
                    if byte_len > 0 {
                        idx.as_ptr() as *const c_void
                    } else {
                        ptr::null()
                    },
                    GL_DYNAMIC_DRAW,
                );
                entry.idx_count = idx.len() as u32;
            }
        }
        true
    }

    fn free_mesh(&mut self, mesh_id: u32) {
        if let Some(m) = self.meshes.remove(&mesh_id) {
            unsafe {
                if m.vao != 0 {
                    (self.gl.glDeleteVertexArrays)(1, &m.vao);
                }
                let bufs = [m.pos_vbo, m.uv_vbo, m.idx_ibo];
                (self.gl.glDeleteBuffers)(3, bufs.as_ptr());
            }
        }
    }

    fn create_target(&mut self) -> Option<Self::Target> {
        Some(OpenGlTarget::empty())
    }

    fn ensure_target(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        samples: u32,
        scale: u32,
    ) -> Option<TargetInfo> {
        let w = width.max(1);
        let h = height.max(1);
        let cap_w = (w.max(target.capacity_width).checked_add(63)? / 64) * 64;
        let cap_h = (h.max(target.capacity_height).checked_add(63)? / 64) * 64;
        if cap_w > self.max_texture_size || cap_h > self.max_texture_size {
            return None;
        }

        let eff_scale = if scale >= 2
            && cap_w <= 8192
            && cap_h <= 8192
            && cap_w * 2 <= self.max_texture_size
            && cap_h * 2 <= self.max_texture_size
        {
            2
        } else {
            1
        };
        let mut eff_samples = if eff_scale > 1 || samples <= 1 {
            1
        } else if samples >= 8 && self.max_samples >= 8 {
            8
        } else if samples >= 4 && self.max_samples >= 4 {
            4
        } else if samples >= 2 && self.max_samples >= 2 {
            2
        } else {
            1
        };

        let needs_rebuild = target.resolve_tex == 0
            || cap_w != target.capacity_width
            || cap_h != target.capacity_height
            || eff_samples != target.effective_samples
            || eff_scale != target.effective_scale;

        if needs_rebuild {
            unsafe {
                let _guard = FboGuard::save(self.gl);
                self.release_target_resources(target);

                let resolve_tex = create_rgba8_texture(&self.gl, cap_w, cap_h);
                let mut resolve_fbo: GLuint = 0;
                (self.gl.glGenFramebuffers)(1, &mut resolve_fbo);
                if resolve_fbo == 0 || resolve_tex == 0 {
                    if resolve_fbo != 0 {
                        (self.gl.glDeleteFramebuffers)(1, &resolve_fbo);
                    }
                    if resolve_tex != 0 {
                        (self.gl.glDeleteTextures)(1, &resolve_tex);
                    }
                    return None;
                }
                (self.gl.glBindFramebuffer)(GL_FRAMEBUFFER, resolve_fbo);
                (self.gl.glFramebufferTexture2D)(
                    GL_FRAMEBUFFER,
                    GL_COLOR_ATTACHMENT0,
                    GL_TEXTURE_2D,
                    resolve_tex,
                    0,
                );
                if (self.gl.glCheckFramebufferStatus)(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE {
                    (self.gl.glDeleteFramebuffers)(1, &resolve_fbo);
                    (self.gl.glDeleteTextures)(1, &resolve_tex);
                    return None;
                }
                target.resolve_tex = resolve_tex;
                target.resolve_fbo = resolve_fbo;

                let draw_w = cap_w * eff_scale;
                let draw_h = cap_h * eff_scale;

                // Try building MSAA FBO if requested; step down (8 -> 4 -> 2 -> 1) and clamp
                // `self.max_samples` on failure so subsequent frames do not loop rebuilding.
                let mut candidate = eff_samples;
                while candidate > 1 {
                    let mut msaa_fbo: GLuint = 0;
                    let mut msaa_col: GLuint = 0;
                    let mut ds_rbo: GLuint = 0;
                    (self.gl.glGenFramebuffers)(1, &mut msaa_fbo);
                    (self.gl.glGenRenderbuffers)(1, &mut msaa_col);
                    (self.gl.glGenRenderbuffers)(1, &mut ds_rbo);

                    let mut ok = msaa_fbo != 0 && msaa_col != 0 && ds_rbo != 0;
                    if ok {
                        self.gl.drain_errors();
                        (self.gl.glBindRenderbuffer)(GL_RENDERBUFFER, msaa_col);
                        (self.gl.glRenderbufferStorageMultisample)(
                            GL_RENDERBUFFER,
                            candidate as GLsizei,
                            GL_RGBA8,
                            draw_w as GLsizei,
                            draw_h as GLsizei,
                        );
                        let col_err = (self.gl.glGetError)();
                        (self.gl.glBindRenderbuffer)(GL_RENDERBUFFER, ds_rbo);
                        (self.gl.glRenderbufferStorageMultisample)(
                            GL_RENDERBUFFER,
                            candidate as GLsizei,
                            GL_DEPTH24_STENCIL8,
                            draw_w as GLsizei,
                            draw_h as GLsizei,
                        );
                        let ds_err = (self.gl.glGetError)();
                        (self.gl.glBindRenderbuffer)(GL_RENDERBUFFER, 0);

                        if col_err == GL_NO_ERROR && ds_err == GL_NO_ERROR {
                            (self.gl.glBindFramebuffer)(GL_FRAMEBUFFER, msaa_fbo);
                            (self.gl.glFramebufferRenderbuffer)(
                                GL_FRAMEBUFFER,
                                GL_COLOR_ATTACHMENT0,
                                GL_RENDERBUFFER,
                                msaa_col,
                            );
                            (self.gl.glFramebufferRenderbuffer)(
                                GL_FRAMEBUFFER,
                                GL_DEPTH_STENCIL_ATTACHMENT,
                                GL_RENDERBUFFER,
                                ds_rbo,
                            );
                            let status = (self.gl.glCheckFramebufferStatus)(GL_FRAMEBUFFER);
                            let fbo_err = (self.gl.glGetError)();
                            ok = status == GL_FRAMEBUFFER_COMPLETE && fbo_err == GL_NO_ERROR;
                        } else {
                            ok = false;
                        }
                    }

                    if ok {
                        target.msaa_fbo = msaa_fbo;
                        target.msaa_color_rbo = msaa_col;
                        target.ds_rbo = ds_rbo;
                        eff_samples = candidate;
                        break;
                    } else {
                        if msaa_fbo != 0 {
                            (self.gl.glDeleteFramebuffers)(1, &msaa_fbo);
                        }
                        if msaa_col != 0 {
                            (self.gl.glDeleteRenderbuffers)(1, &msaa_col);
                        }
                        if ds_rbo != 0 {
                            (self.gl.glDeleteRenderbuffers)(1, &ds_rbo);
                        }
                        self.gl.drain_errors();
                        let next_candidate = if candidate > 4 {
                            4
                        } else if candidate > 2 {
                            2
                        } else {
                            1
                        };
                        self.max_samples = self.max_samples.min(next_candidate);
                        candidate = next_candidate;
                        eff_samples = next_candidate;
                    }
                }

                if eff_samples == 1 && eff_scale > 1 {
                    let ssaa_tex = create_rgba8_texture(&self.gl, draw_w, draw_h);
                    let mut ssaa_fbo: GLuint = 0;
                    let mut ds_rbo: GLuint = 0;
                    (self.gl.glGenFramebuffers)(1, &mut ssaa_fbo);
                    (self.gl.glGenRenderbuffers)(1, &mut ds_rbo);
                    if ssaa_fbo == 0 || ssaa_tex == 0 || ds_rbo == 0 {
                        if ssaa_fbo != 0 {
                            (self.gl.glDeleteFramebuffers)(1, &ssaa_fbo);
                        }
                        if ssaa_tex != 0 {
                            (self.gl.glDeleteTextures)(1, &ssaa_tex);
                        }
                        if ds_rbo != 0 {
                            (self.gl.glDeleteRenderbuffers)(1, &ds_rbo);
                        }
                        self.release_target_resources(target);
                        return None;
                    }
                    (self.gl.glBindRenderbuffer)(GL_RENDERBUFFER, ds_rbo);
                    (self.gl.glRenderbufferStorage)(
                        GL_RENDERBUFFER,
                        GL_DEPTH24_STENCIL8,
                        draw_w as GLsizei,
                        draw_h as GLsizei,
                    );
                    (self.gl.glBindRenderbuffer)(GL_RENDERBUFFER, 0);

                    (self.gl.glBindFramebuffer)(GL_FRAMEBUFFER, ssaa_fbo);
                    (self.gl.glFramebufferTexture2D)(
                        GL_FRAMEBUFFER,
                        GL_COLOR_ATTACHMENT0,
                        GL_TEXTURE_2D,
                        ssaa_tex,
                        0,
                    );
                    (self.gl.glFramebufferRenderbuffer)(
                        GL_FRAMEBUFFER,
                        GL_DEPTH_STENCIL_ATTACHMENT,
                        GL_RENDERBUFFER,
                        ds_rbo,
                    );
                    if (self.gl.glCheckFramebufferStatus)(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE
                    {
                        (self.gl.glDeleteFramebuffers)(1, &ssaa_fbo);
                        (self.gl.glDeleteTextures)(1, &ssaa_tex);
                        (self.gl.glDeleteRenderbuffers)(1, &ds_rbo);
                        self.release_target_resources(target);
                        return None;
                    }
                    target.ssaa_fbo = ssaa_fbo;
                    target.ssaa_color_tex = ssaa_tex;
                    target.ds_rbo = ds_rbo;
                } else if eff_samples == 1 {
                    // Single-sampled 1x: attach depth/stencil directly to `resolve_fbo`.
                    let mut ds_rbo: GLuint = 0;
                    (self.gl.glGenRenderbuffers)(1, &mut ds_rbo);
                    if ds_rbo == 0 {
                        self.release_target_resources(target);
                        return None;
                    }
                    (self.gl.glBindRenderbuffer)(GL_RENDERBUFFER, ds_rbo);
                    (self.gl.glRenderbufferStorage)(
                        GL_RENDERBUFFER,
                        GL_DEPTH24_STENCIL8,
                        draw_w as GLsizei,
                        draw_h as GLsizei,
                    );
                    (self.gl.glBindRenderbuffer)(GL_RENDERBUFFER, 0);

                    (self.gl.glBindFramebuffer)(GL_FRAMEBUFFER, target.resolve_fbo);
                    (self.gl.glFramebufferRenderbuffer)(
                        GL_FRAMEBUFFER,
                        GL_DEPTH_STENCIL_ATTACHMENT,
                        GL_RENDERBUFFER,
                        ds_rbo,
                    );
                    if (self.gl.glCheckFramebufferStatus)(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE
                    {
                        (self.gl.glDeleteRenderbuffers)(1, &ds_rbo);
                        self.release_target_resources(target);
                        return None;
                    }
                    target.ds_rbo = ds_rbo;
                }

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
            native_format: GL_RGBA8 as i32,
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
        let Some(needed) = w.checked_mul(h).and_then(|p| p.checked_mul(4)) else {
            return false;
        };
        if target.resolve_fbo == 0
            || w == 0
            || h == 0
            || width > target.capacity_width
            || height > target.capacity_height
            || out_rgba_premul.len() < needed
        {
            return false;
        }
        unsafe {
            let _guard = ReadbackGuard::save(self.gl);
            self.gl.drain_errors();
            (self.gl.glBindFramebuffer)(GL_READ_FRAMEBUFFER, target.resolve_fbo);
            (self.gl.glReadBuffer)(GL_COLOR_ATTACHMENT0);
            (self.gl.glReadPixels)(
                0,
                0,
                width as GLsizei,
                height as GLsizei,
                GL_RGBA,
                GL_UNSIGNED_BYTE,
                out_rgba_premul.as_mut_ptr() as *mut c_void,
            );
            (self.gl.glGetError)() == GL_NO_ERROR
        }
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
        if target.resolve_fbo == 0
            || width == 0
            || height == 0
            || width > target.capacity_width
            || height > target.capacity_height
        {
            return false;
        }
        let scale = target.effective_scale.max(1);
        let draw_w = width * scale;
        let draw_h = height * scale;
        let root_is_msaa = target.effective_samples > 1 && target.msaa_fbo != 0;
        let root_fbo = if root_is_msaa {
            target.msaa_fbo
        } else if scale > 1 && target.ssaa_fbo != 0 {
            target.ssaa_fbo
        } else {
            target.resolve_fbo
        };

        unsafe {
            let _guard = FullStateGuard::save(self.gl, self.is_gles);
            if !self.is_gles {
                if root_is_msaa {
                    (self.gl.glEnable)(GL_MULTISAMPLE);
                } else {
                    (self.gl.glDisable)(GL_MULTISAMPLE);
                }
            }
            (self.gl.glDisable)(GL_DEPTH_TEST);
            (self.gl.glDepthMask)(0);
            (self.gl.glViewport)(0, 0, draw_w as GLsizei, draw_h as GLsizei);

            let mut active_pass = PassTarget::Root;
            let mut active_has_stencil = true;

            let bind_pass = |this: &mut Self, pass: PassTarget| -> Option<bool> {
                match pass {
                    PassTarget::Root => {
                        (this.gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, root_fbo);
                        if !this.is_gles {
                            if root_is_msaa {
                                (this.gl.glEnable)(GL_MULTISAMPLE);
                            } else {
                                (this.gl.glDisable)(GL_MULTISAMPLE);
                            }
                        }
                        Some(true)
                    }
                    PassTarget::Layer(d) => {
                        if !this.ensure_layer(d as usize, draw_w, draw_h) {
                            return None;
                        }
                        let fbo = this.layers[d as usize].fbo;
                        (this.gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, fbo);
                        if !this.is_gles {
                            (this.gl.glDisable)(GL_MULTISAMPLE);
                        }
                        Some(this.layers[d as usize].has_stencil)
                    }
                    PassTarget::Mask => {
                        let mut slot = this.mask_offscreen.take();
                        let ok = this.ensure_offscreen_slot(&mut slot, draw_w, draw_h, false);
                        this.mask_offscreen = slot;
                        if !ok {
                            return None;
                        }
                        let fbo = this.mask_offscreen.as_ref().unwrap().fbo;
                        (this.gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, fbo);
                        if !this.is_gles {
                            (this.gl.glDisable)(GL_MULTISAMPLE);
                        }
                        Some(false)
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
                        let Some(has_st) = bind_pass(self, pass) else {
                            return false;
                        };
                        active_has_stencil = has_st;

                        if let Some(rect) = clear_color {
                            (self.gl.glColorMask)(1, 1, 1, 1);
                            (self.gl.glClearColor)(0.0, 0.0, 0.0, 0.0);
                            if rect[0] == 0
                                && rect[1] == 0
                                && rect[2] >= draw_w
                                && rect[3] >= draw_h
                            {
                                (self.gl.glDisable)(GL_SCISSOR_TEST);
                                (self.gl.glClear)(GL_COLOR_BUFFER_BIT);
                            } else if rect[2] > 0 && rect[3] > 0 {
                                // Align offscreen scratch clears (Layer/Mask) to 2x2 fragment-quad
                                // boundaries so MSAA drivers (e.g. Mesa llvmpipe) never read stale
                                // pixels from prior draws at odd scissor edges.
                                let align_quad =
                                    matches!(pass, PassTarget::Layer(_) | PassTarget::Mask);
                                let x0 = if align_quad {
                                    (rect[0] & !1).min(draw_w)
                                } else {
                                    rect[0].min(draw_w)
                                };
                                let y0 = if align_quad {
                                    (rect[1] & !1).min(draw_h)
                                } else {
                                    rect[1].min(draw_h)
                                };
                                let x1 = if align_quad {
                                    (rect[0].saturating_add(rect[2]).saturating_add(1) & !1)
                                        .min(draw_w)
                                } else {
                                    rect[0].saturating_add(rect[2]).min(draw_w)
                                };
                                let y1 = if align_quad {
                                    (rect[1].saturating_add(rect[3]).saturating_add(1) & !1)
                                        .min(draw_h)
                                } else {
                                    rect[1].saturating_add(rect[3]).min(draw_h)
                                };
                                if x1 > x0 && y1 > y0 {
                                    (self.gl.glEnable)(GL_SCISSOR_TEST);
                                    (self.gl.glScissor)(
                                        x0 as GLint,
                                        y0 as GLint,
                                        (x1 - x0) as GLsizei,
                                        (y1 - y0) as GLsizei,
                                    );
                                    (self.gl.glClear)(GL_COLOR_BUFFER_BIT);
                                }
                            }
                        }
                        if clear_stencil && active_has_stencil {
                            (self.gl.glDisable)(GL_SCISSOR_TEST);
                            (self.gl.glStencilMask)(0xFF);
                            (self.gl.glClearStencil)(0);
                            (self.gl.glClear)(GL_STENCIL_BUFFER_BIT);
                        }
                    }
                    LowOp::ClearStencil => {
                        if active_has_stencil {
                            (self.gl.glDisable)(GL_SCISSOR_TEST);
                            (self.gl.glStencilMask)(0xFF);
                            (self.gl.glClearStencil)(0);
                            (self.gl.glClear)(GL_STENCIL_BUFFER_BIT);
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
                        if scissor[2] == 0 || scissor[3] == 0 {
                            continue;
                        }
                        let (tex0_gl, samp0_gl) = if texture_id != 0 {
                            let Some(te) = self.textures.get(&texture_id) else {
                                continue;
                            };
                            (te.tex, self.sampler_for(te, nearest_mag))
                        } else {
                            (self.dummy_tex, self.sampler_nearest)
                        };

                        let mask_tex_opt = self
                            .mask_offscreen
                            .as_ref()
                            .filter(|m| m.width >= draw_w && m.height >= draw_h)
                            .map(|m| m.color_tex);
                        let effective_mask = if matches!(active_pass, PassTarget::Mask) {
                            MaskSampling::None
                        } else {
                            match mask {
                                MaskSampling::None => MaskSampling::None,
                                MaskSampling::Normal => {
                                    if mask_tex_opt.is_some() {
                                        MaskSampling::Normal
                                    } else {
                                        continue;
                                    }
                                }
                                MaskSampling::Inverted => {
                                    if mask_tex_opt.is_some() {
                                        MaskSampling::Inverted
                                    } else {
                                        MaskSampling::None
                                    }
                                }
                            }
                        };
                        let mask_tex_gl = if !matches!(effective_mask, MaskSampling::None) {
                            mask_tex_opt.unwrap()
                        } else {
                            self.dummy_tex
                        };

                        let (shader_kind, solid_rgba, surf_tex_gl, flip_y, h0, h1, h2) =
                            match shader {
                                MeshShaderMode::Textured => {
                                    (0, [0.0; 4], self.dummy_tex, 0, [0.0; 3], [0.0; 3], [0.0; 3])
                                }
                                MeshShaderMode::SolidColor(rgba) => {
                                    (1, rgba, self.dummy_tex, 0, [0.0; 3], [0.0; 3], [0.0; 3])
                                }
                                MeshShaderMode::MaskAlpha => {
                                    (2, [0.0; 4], self.dummy_tex, 0, [0.0; 3], [0.0; 3], [0.0; 3])
                                }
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
                                        se.tex,
                                        if flip_y { 1 } else { 0 },
                                        [homography_inv[0], homography_inv[1], homography_inv[2]],
                                        [homography_inv[3], homography_inv[4], homography_inv[5]],
                                        [homography_inv[6], homography_inv[7], homography_inv[8]],
                                    )
                                }
                            };

                        // Bind geometry (VAO + index count)
                        let idx_count = match source {
                            TriSource::CachedMesh(id) => {
                                let Some(m) = self.meshes.get(&id) else {
                                    continue;
                                };
                                if m.pos_count == 0 || m.idx_count == 0 {
                                    continue;
                                }
                                if m.uv_count == 0
                                    && !matches!(shader, MeshShaderMode::SolidColor(_))
                                {
                                    continue;
                                }
                                (self.gl.glBindVertexArray)(m.vao);
                                m.idx_count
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
                                let pos_slice = &scratch.floats[pos_offset..pos_offset + pos_len];
                                let uv_slice = if uv_len > 0 {
                                    &scratch.floats[uv_offset..uv_offset + uv_len]
                                } else {
                                    pos_slice
                                };
                                let idx_slice = &scratch.indices[idx_offset..idx_offset + idx_len];
                                (self.gl.glBindVertexArray)(self.vao_inline);
                                (self.gl.glBindBuffer)(GL_ARRAY_BUFFER, self.inline_pos_vbo);
                                (self.gl.glBufferData)(
                                    GL_ARRAY_BUFFER,
                                    std::mem::size_of_val(pos_slice) as GLsizeiptr,
                                    pos_slice.as_ptr() as *const c_void,
                                    GL_STREAM_DRAW,
                                );
                                (self.gl.glBindBuffer)(GL_ARRAY_BUFFER, self.inline_uv_vbo);
                                (self.gl.glBufferData)(
                                    GL_ARRAY_BUFFER,
                                    std::mem::size_of_val(uv_slice) as GLsizeiptr,
                                    uv_slice.as_ptr() as *const c_void,
                                    GL_STREAM_DRAW,
                                );
                                (self.gl.glBindBuffer)(GL_ELEMENT_ARRAY_BUFFER, self.inline_idx_ibo);
                                (self.gl.glBufferData)(
                                    GL_ELEMENT_ARRAY_BUFFER,
                                    std::mem::size_of_val(idx_slice) as GLsizeiptr,
                                    idx_slice.as_ptr() as *const c_void,
                                    GL_STREAM_DRAW,
                                );
                                idx_len as u32
                            }
                        };

                        // Pipeline state
                        self.apply_blend(Some(blend));
                        self.apply_cull(cull);
                        self.apply_stencil(stencil, active_has_stencil);
                        let cw: GLboolean = if color_write { 1 } else { 0 };
                        (self.gl.glColorMask)(cw, cw, cw, cw);
                        (self.gl.glEnable)(GL_SCISSOR_TEST);
                        (self.gl.glScissor)(
                            scissor[0] as GLint,
                            scissor[1] as GLint,
                            scissor[2] as GLsizei,
                            scissor[3] as GLsizei,
                        );

                        // Textures & samplers
                        (self.gl.glActiveTexture)(GL_TEXTURE0);
                        (self.gl.glBindTexture)(GL_TEXTURE_2D, tex0_gl);
                        (self.gl.glBindSampler)(0, samp0_gl);
                        (self.gl.glActiveTexture)(GL_TEXTURE0 + 1);
                        (self.gl.glBindTexture)(GL_TEXTURE_2D, mask_tex_gl);
                        (self.gl.glBindSampler)(1, self.sampler_nearest);
                        (self.gl.glActiveTexture)(GL_TEXTURE0 + 2);
                        (self.gl.glBindTexture)(GL_TEXTURE_2D, surf_tex_gl);
                        (self.gl.glBindSampler)(2, self.sampler_bilinear);

                        // Program & uniforms
                        let pm = &self.prog_mesh;
                        (self.gl.glUseProgram)(pm.prog);
                        (self.gl.glUniform4f)(
                            pm.u_transform,
                            transform[0],
                            transform[1],
                            transform[2],
                            transform[3],
                        );
                        (self.gl.glUniform2f)(pm.u_target_size, draw_w as f32, draw_h as f32);
                        (self.gl.glUniform4f)(
                            pm.u_solid_rgba,
                            solid_rgba[0],
                            solid_rgba[1],
                            solid_rgba[2],
                            solid_rgba[3],
                        );
                        (self.gl.glUniform4f)(
                            pm.u_mult_opacity,
                            multiply[0],
                            multiply[1],
                            multiply[2],
                            opacity,
                        );
                        let mask_flag = match effective_mask {
                            MaskSampling::None => 0.0,
                            MaskSampling::Normal => 1.0,
                            MaskSampling::Inverted => 2.0,
                        };
                        (self.gl.glUniform4f)(
                            pm.u_screen_flags,
                            screen[0],
                            screen[1],
                            screen[2],
                            mask_flag,
                        );
                        (self.gl.glUniform2i)(pm.u_shader_flip, shader_kind, flip_y);
                        if shader_kind == 3 {
                            (self.gl.glUniform3f)(pm.u_homog_row0, h0[0], h0[1], h0[2]);
                            (self.gl.glUniform3f)(pm.u_homog_row1, h1[0], h1[1], h1[2]);
                            (self.gl.glUniform3f)(pm.u_homog_row2, h2[0], h2[1], h2[2]);
                        }

                        (self.gl.glDrawElements)(
                            GL_TRIANGLES,
                            idx_count as GLsizei,
                            GL_UNSIGNED_INT,
                            ptr::null(),
                        );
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
                            || matches!(dst, PassTarget::Mask)
                            || dst == PassTarget::Layer(src_depth)
                        {
                            continue;
                        }

                        // Validate `dst` and resolve its source FBO BEFORE creating or touching
                        // `snapshot_offscreen` so an invalid `dst` never mutates FBO bindings.
                        let (src_fbo, src_w, src_h) = match dst {
                            PassTarget::Root => (
                                root_fbo,
                                target.capacity_width * scale,
                                target.capacity_height * scale,
                            ),
                            PassTarget::Layer(d) => {
                                if d as usize >= self.layers.len() {
                                    continue;
                                }
                                let l = &self.layers[d as usize];
                                (l.fbo, l.width, l.height)
                            }
                            PassTarget::Mask => continue,
                        };

                        let mask_tex_opt = self
                            .mask_offscreen
                            .as_ref()
                            .filter(|m| m.width >= draw_w && m.height >= draw_h)
                            .map(|m| m.color_tex);
                        let effective_mask = match mask {
                            MaskSampling::None => MaskSampling::None,
                            MaskSampling::Normal => {
                                if mask_tex_opt.is_some() {
                                    MaskSampling::Normal
                                } else {
                                    // Mask is empty everywhere; switch to `dst` pass and skip draw.
                                    active_pass = dst;
                                    let Some(has_st) = bind_pass(self, dst) else {
                                        return false;
                                    };
                                    active_has_stencil = has_st;
                                    continue;
                                }
                            }
                            MaskSampling::Inverted => {
                                if mask_tex_opt.is_some() {
                                    MaskSampling::Inverted
                                } else {
                                    MaskSampling::None
                                }
                            }
                        };

                        let mut snap_slot = self.snapshot_offscreen.take();
                        let snap_ok =
                            self.ensure_offscreen_slot(&mut snap_slot, draw_w, draw_h, false);
                        self.snapshot_offscreen = snap_slot;
                        if !snap_ok {
                            // `create_offscreen` may have left `GL_DRAW_FRAMEBUFFER` on 0; abort
                            // cleanly so `FullStateGuard` restores host FBOs immediately.
                            return false;
                        }
                        let (snap_fbo, snap_tex, snap_w, snap_h) = {
                            let s = self.snapshot_offscreen.as_ref().unwrap();
                            (s.fbo, s.color_tex, s.width, s.height)
                        };

                        // Blit (or MSAA-resolve) `dst` sub-rectangle into `snapshot_offscreen`.
                        let max_w = src_w.min(snap_w);
                        let max_h = src_h.min(snap_h);
                        let left = scissor[0].min(max_w);
                        let top = scissor[1].min(max_h);
                        let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                        let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                        if left < right && top < bottom {
                            (self.gl.glDisable)(GL_SCISSOR_TEST);
                            (self.gl.glColorMask)(1, 1, 1, 1);
                            (self.gl.glBindFramebuffer)(GL_READ_FRAMEBUFFER, src_fbo);
                            (self.gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, snap_fbo);
                            (self.gl.glBlitFramebuffer)(
                                left as GLint,
                                top as GLint,
                                right as GLint,
                                bottom as GLint,
                                left as GLint,
                                top as GLint,
                                right as GLint,
                                bottom as GLint,
                                GL_COLOR_BUFFER_BIT,
                                GL_NEAREST,
                            );
                        }

                        // Bind destination pass and draw fullscreen composite triangle with scissor.
                        active_pass = dst;
                        let Some(has_st) = bind_pass(self, dst) else {
                            return false;
                        };
                        active_has_stencil = has_st;

                        let layer_tex = self.layers[src_depth as usize].color_tex;
                        let mask_tex = if !matches!(effective_mask, MaskSampling::None) {
                            mask_tex_opt.unwrap()
                        } else {
                            self.dummy_tex
                        };

                        self.apply_blend(None);
                        self.apply_cull(CullMode::None);
                        (self.gl.glDisable)(GL_STENCIL_TEST);
                        (self.gl.glColorMask)(1, 1, 1, 1);
                        (self.gl.glEnable)(GL_SCISSOR_TEST);
                        (self.gl.glScissor)(
                            scissor[0] as GLint,
                            scissor[1] as GLint,
                            scissor[2] as GLsizei,
                            scissor[3] as GLsizei,
                        );

                        (self.gl.glActiveTexture)(GL_TEXTURE0);
                        (self.gl.glBindTexture)(GL_TEXTURE_2D, layer_tex);
                        (self.gl.glBindSampler)(0, self.sampler_nearest);
                        (self.gl.glActiveTexture)(GL_TEXTURE0 + 1);
                        (self.gl.glBindTexture)(GL_TEXTURE_2D, snap_tex);
                        (self.gl.glBindSampler)(1, self.sampler_nearest);
                        (self.gl.glActiveTexture)(GL_TEXTURE0 + 2);
                        (self.gl.glBindTexture)(GL_TEXTURE_2D, mask_tex);
                        (self.gl.glBindSampler)(2, self.sampler_nearest);

                        let pc = &self.prog_comp;
                        (self.gl.glUseProgram)(pc.prog);
                        (self.gl.glUniform4i)(
                            pc.u_modes,
                            color_mode as GLint,
                            alpha_mode as GLint,
                            if matches!(effective_mask, MaskSampling::None) {
                                0
                            } else {
                                1
                            },
                            if matches!(effective_mask, MaskSampling::Inverted) {
                                1
                            } else {
                                0
                            },
                        );
                        (self.gl.glUniform4f)(
                            pc.u_mult_opacity,
                            multiply[0],
                            multiply[1],
                            multiply[2],
                            opacity,
                        );
                        (self.gl.glUniform3f)(pc.u_screen_col, screen[0], screen[1], screen[2]);

                        (self.gl.glBindVertexArray)(self.vao_empty);
                        (self.gl.glDrawArrays)(GL_TRIANGLES, 0, 3);
                    }
                }
            }

            // Final MSAA resolve or 2x SSAA downsample into `target.resolve_fbo` (`target.resolve_tex`).
            let out_w = width;
            let out_h = height;
            if target.effective_samples > 1 && target.msaa_fbo != 0 {
                (self.gl.glDisable)(GL_SCISSOR_TEST);
                (self.gl.glColorMask)(1, 1, 1, 1);
                (self.gl.glBindFramebuffer)(GL_READ_FRAMEBUFFER, target.msaa_fbo);
                (self.gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, target.resolve_fbo);
                (self.gl.glBlitFramebuffer)(
                    0,
                    0,
                    out_w as GLint,
                    out_h as GLint,
                    0,
                    0,
                    out_w as GLint,
                    out_h as GLint,
                    GL_COLOR_BUFFER_BIT,
                    GL_NEAREST,
                );
            } else if scale == 2 && target.ssaa_color_tex != 0 {
                (self.gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, target.resolve_fbo);
                (self.gl.glDisable)(GL_SCISSOR_TEST);
                (self.gl.glDisable)(GL_STENCIL_TEST);
                self.apply_blend(None);
                self.apply_cull(CullMode::None);
                (self.gl.glColorMask)(1, 1, 1, 1);
                (self.gl.glClearColor)(0.0, 0.0, 0.0, 0.0);
                (self.gl.glClear)(GL_COLOR_BUFFER_BIT);

                (self.gl.glViewport)(0, 0, out_w as GLsizei, out_h as GLsizei);
                (self.gl.glEnable)(GL_SCISSOR_TEST);
                (self.gl.glScissor)(0, 0, out_w as GLint, out_h as GLint);

                (self.gl.glActiveTexture)(GL_TEXTURE0);
                (self.gl.glBindTexture)(GL_TEXTURE_2D, target.ssaa_color_tex);
                (self.gl.glBindSampler)(0, self.sampler_bilinear);

                (self.gl.glUseProgram)(self.prog_down.prog);
                (self.gl.glUniform2f)(
                    self.prog_down.u_inv_src_size,
                    1.0 / (target.capacity_width * 2) as f32,
                    1.0 / (target.capacity_height * 2) as f32,
                );
                (self.gl.glBindVertexArray)(self.vao_empty);
                (self.gl.glDrawArrays)(GL_TRIANGLES, 0, 3);
            }
        }
        true
    }
}
