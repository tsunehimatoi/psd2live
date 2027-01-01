//! Metal render-pass encoding, frame execution (`execute_frame`), and macOS hardware parity tests.

use super::sys::{
    cls, objc_msgSend, release_obj, retain_obj, sel, AutoreleasePool, Class, CompositeUniforms,
    DownsampleUniforms, Id, MTLClearColor, MTLOrigin, MTLScissorRect, MTLSize, MTLViewport,
    MeshUniforms, MetalTarget, MtlOffscreen, NSInteger, NSUInteger, PipelineKey, Sel,
    MTL_CULL_MODE_BACK, MTL_CULL_MODE_FRONT, MTL_CULL_MODE_NONE, MTL_INDEX_TYPE_UINT32,
    MTL_LOAD_ACTION_CLEAR, MTL_LOAD_ACTION_LOAD, MTL_PRIMITIVE_TYPE_TRIANGLE,
    MTL_STORE_ACTION_DONT_CARE, MTL_STORE_ACTION_MULTISAMPLE_RESOLVE, MTL_STORE_ACTION_STORE,
    MTL_STORE_ACTION_STORE_AND_MULTISAMPLE_RESOLVE, MTL_WINDING_COUNTER_CLOCKWISE,
};
use super::MetalBackend;
use crate::gpu::{
    CullMode, FrameScratch, HwBlend, LowOp, MaskSampling, MeshShaderMode, PassTarget, StencilMode,
    TriSource,
};
use std::ffi::c_void;
use std::mem::transmute;
use std::ptr;

pub(super) fn execute_frame(
    backend: &mut MetalBackend,
    target: &mut MetalTarget,
    width: u32,
    height: u32,
    scratch: &FrameScratch,
    ops: &[LowOp],
) -> bool {
    if target.resolve_tex.is_null()
        || width == 0
        || height == 0
        || width > target.capacity_width
        || height > target.capacity_height
    {
        return false;
    }
    if ops.is_empty() {
        return true;
    }
    let _pool = AutoreleasePool::new();
    let scale = target.effective_scale.max(1);
    let (Some(draw_w), Some(draw_h)) = (width.checked_mul(scale), height.checked_mul(scale))
    else {
        return false;
    };
    let clamp_scissor = |rect: [u32; 4], max_w: u32, max_h: u32| -> Option<MTLScissorRect> {
        if rect[2] == 0 || rect[3] == 0 || rect[0] >= max_w || rect[1] >= max_h {
            return None;
        }
        let w = rect[2].min(max_w - rect[0]);
        let h = rect[3].min(max_h - rect[1]);
        if w == 0 || h == 0 {
            return None;
        }
        Some(MTLScissorRect {
            x: rect[0] as NSUInteger,
            y: rect[1] as NSUInteger,
            width: w as NSUInteger,
            height: h as NSUInteger,
        })
    };

    unsafe {
        backend.reclaim_pages();
        let get_id: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
        let call0: unsafe extern "C" fn(Id, Sel) = transmute(objc_msgSend as *const ());
        let new_f: unsafe extern "C" fn(Class, Sel) -> Id = transmute(objc_msgSend as *const ());
        let set_id: unsafe extern "C" fn(Id, Sel, Id) = transmute(objc_msgSend as *const ());
        let set_uint: unsafe extern "C" fn(Id, Sel, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let set_u32: unsafe extern "C" fn(Id, Sel, u32) = transmute(objc_msgSend as *const ());
        let set_clear_col: unsafe extern "C" fn(Id, Sel, MTLClearColor) =
            transmute(objc_msgSend as *const ());
        let get_at: unsafe extern "C" fn(Id, Sel, NSUInteger) -> Id =
            transmute(objc_msgSend as *const ());
        let enc_with_desc: unsafe extern "C" fn(Id, Sel, Id) -> Id =
            transmute(objc_msgSend as *const ());
        let set_vp: unsafe extern "C" fn(Id, Sel, MTLViewport) =
            transmute(objc_msgSend as *const ());
        let set_sc: unsafe extern "C" fn(Id, Sel, MTLScissorRect) =
            transmute(objc_msgSend as *const ());
        let set_buf: unsafe extern "C" fn(Id, Sel, Id, NSUInteger, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let set_bytes: unsafe extern "C" fn(Id, Sel, *const c_void, NSUInteger, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let set_tex: unsafe extern "C" fn(Id, Sel, Id, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let set_samp: unsafe extern "C" fn(Id, Sel, Id, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let draw_indexed: unsafe extern "C" fn(
            Id,
            Sel,
            NSUInteger,
            NSUInteger,
            NSUInteger,
            Id,
            NSUInteger,
        ) = transmute(objc_msgSend as *const ());
        let draw_prims: unsafe extern "C" fn(Id, Sel, NSUInteger, NSUInteger, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let blit_copy: unsafe extern "C" fn(
            Id,
            Sel,
            Id,
            NSUInteger,
            NSUInteger,
            MTLOrigin,
            MTLSize,
            Id,
            NSUInteger,
            NSUInteger,
            MTLOrigin,
        ) = transmute(objc_msgSend as *const ());

        let cmd_buf = get_id(backend.queue, sel(c"commandBuffer"));
        if cmd_buf.is_null() {
            return false;
        }

        let mut encoder: Id = ptr::null_mut();
        let mut active_pass = PassTarget::Root;
        let mut active_samples: u8 = 1;
        let mut active_has_stencil = false;
        let mut root_touched = false;

        let close_encoder = |enc: &mut Id| {
            if !enc.is_null() {
                call0(*enc, sel(c"endEncoding"));
                *enc = ptr::null_mut();
            }
        };

        let open_pass = |this: &mut MetalBackend,
                         enc: &mut Id,
                         pass: PassTarget,
                         clear_full: bool,
                         clear_stencil: bool,
                         final_pass_hint: bool|
         -> Option<(u8, bool)> {
            close_encoder(enc);
            let (color_tex, resolve_tex, stencil_tex, samples): (Id, Id, Id, u8) = match pass {
                PassTarget::Root => {
                    if target.effective_samples > 1 {
                        (
                            target.msaa_color_tex,
                            target.resolve_tex,
                            target.stencil_tex,
                            target.effective_samples as u8,
                        )
                    } else if target.effective_scale > 1 {
                        (
                            target.ssaa_color_tex,
                            ptr::null_mut(),
                            target.stencil_tex,
                            1,
                        )
                    } else {
                        (target.resolve_tex, ptr::null_mut(), target.stencil_tex, 1)
                    }
                }
                PassTarget::Layer(d) => {
                    while this.layers.len() <= d as usize {
                        this.layers.push(MtlOffscreen::empty());
                    }
                    if !MetalBackend::ensure_offscreen(
                        this.device,
                        this.has_unified_memory,
                        &mut this.layers[d as usize],
                        draw_w,
                        draw_h,
                        true,
                    ) {
                        return None;
                    }
                    let l = &this.layers[d as usize];
                    (l.color_tex, ptr::null_mut(), l.stencil_tex, 1)
                }
                PassTarget::Mask => {
                    if !MetalBackend::ensure_offscreen(
                        this.device,
                        this.has_unified_memory,
                        &mut this.mask_offscreen,
                        draw_w,
                        draw_h,
                        false,
                    ) {
                        return None;
                    }
                    (
                        this.mask_offscreen.color_tex,
                        ptr::null_mut(),
                        ptr::null_mut(),
                        1,
                    )
                }
            };

            let rp_desc = new_f(cls(c"MTLRenderPassDescriptor"), sel(c"new"));
            let col_arr = get_id(rp_desc, sel(c"colorAttachments"));
            let col0 = get_at(col_arr, sel(c"objectAtIndexedSubscript:"), 0);
            set_id(col0, sel(c"setTexture:"), color_tex);
            set_uint(
                col0,
                sel(c"setLoadAction:"),
                if clear_full {
                    MTL_LOAD_ACTION_CLEAR
                } else {
                    MTL_LOAD_ACTION_LOAD
                },
            );
            if clear_full {
                set_clear_col(
                    col0,
                    sel(c"setClearColor:"),
                    MTLClearColor {
                        red: 0.0,
                        green: 0.0,
                        blue: 0.0,
                        alpha: 0.0,
                    },
                );
            }
            if !resolve_tex.is_null() {
                set_id(col0, sel(c"setResolveTexture:"), resolve_tex);
                set_uint(
                    col0,
                    sel(c"setStoreAction:"),
                    if final_pass_hint {
                        MTL_STORE_ACTION_MULTISAMPLE_RESOLVE
                    } else {
                        MTL_STORE_ACTION_STORE_AND_MULTISAMPLE_RESOLVE
                    },
                );
            } else {
                set_uint(col0, sel(c"setStoreAction:"), MTL_STORE_ACTION_STORE);
            }

            let has_stencil = !stencil_tex.is_null();
            if has_stencil {
                let st_att = get_id(rp_desc, sel(c"stencilAttachment"));
                set_id(st_att, sel(c"setTexture:"), stencil_tex);
                set_uint(
                    st_att,
                    sel(c"setLoadAction:"),
                    if clear_stencil {
                        MTL_LOAD_ACTION_CLEAR
                    } else {
                        MTL_LOAD_ACTION_LOAD
                    },
                );
                if clear_stencil {
                    set_u32(st_att, sel(c"setClearStencil:"), 0);
                }
                set_uint(st_att, sel(c"setStoreAction:"), MTL_STORE_ACTION_STORE);
            }

            let new_enc = enc_with_desc(
                cmd_buf,
                sel(c"renderCommandEncoderWithDescriptor:"),
                rp_desc,
            );
            release_obj(rp_desc);
            if new_enc.is_null() {
                return None;
            }
            set_vp(
                new_enc,
                sel(c"setViewport:"),
                MTLViewport {
                    origin_x: 0.0,
                    origin_y: 0.0,
                    width: draw_w as f64,
                    height: draw_h as f64,
                    znear: 0.0,
                    zfar: 1.0,
                },
            );
            set_uint(
                new_enc,
                sel(c"setFrontFacingWinding:"),
                MTL_WINDING_COUNTER_CLOCKWISE,
            );
            *enc = new_enc;
            Some((samples, has_stencil))
        };

        let _ = MTL_STORE_ACTION_DONT_CARE;
        let _ = NSInteger::default();

        for (op_idx, op) in ops.iter().enumerate() {
            let is_last_pass_start = !ops[op_idx + 1..]
                .iter()
                .any(|next| matches!(next, LowOp::BeginPass { .. } | LowOp::CompositeLayer { .. } | LowOp::ClearStencil));

            match *op {
                LowOp::BeginPass {
                    pass,
                    clear_color,
                    clear_stencil,
                } => {
                    active_pass = pass;
                    if matches!(pass, PassTarget::Root) {
                        root_touched = true;
                    }
                    let is_full_clear = matches!(
                        clear_color,
                        Some([0, 0, cw, ch]) if cw >= draw_w && ch >= draw_h
                    );
                    let Some((s, hs)) = open_pass(
                        backend,
                        &mut encoder,
                        pass,
                        is_full_clear,
                        clear_stencil,
                        is_last_pass_start && matches!(pass, PassTarget::Root),
                    ) else {
                        close_encoder(&mut encoder);
                        return false;
                    };
                    active_samples = s;
                    active_has_stencil = hs;

                    // Sub-rect transparent clear via blending-disabled full-screen quad clipped to scissor.
                    if let Some(rect) = clear_color {
                        if !is_full_clear {
                            if let Some(mtl_sc) = clamp_scissor(rect, draw_w, draw_h) {
                                let clear_quad_verts: [f32; 12] = [
                                    0.0,
                                    0.0,
                                    draw_w as f32,
                                    0.0,
                                    0.0,
                                    draw_h as f32,
                                    draw_w as f32,
                                    0.0,
                                    draw_w as f32,
                                    draw_h as f32,
                                    0.0,
                                    draw_h as f32,
                                ];
                                let clear_idx: [u32; 6] = [0, 1, 2, 3, 4, 5];
                                if let (Some((vb, v_off)), Some((ib, i_off)), Some(pso)) = (
                                    backend.alloc_upload_bytes(std::slice::from_raw_parts(
                                        clear_quad_verts.as_ptr() as *const u8,
                                        48,
                                    )),
                                    backend.alloc_upload_bytes(std::slice::from_raw_parts(
                                        clear_idx.as_ptr() as *const u8,
                                        24,
                                    )),
                                    backend.pipeline_for(PipelineKey {
                                        program: 0,
                                        samples: active_samples,
                                        stencil_attached: active_has_stencil,
                                        blend: 0,
                                        color_write: true,
                                    }),
                                ) {
                                    let uni = MeshUniforms {
                                        transform: [1.0, 0.0, 1.0, 0.0],
                                        target_size: [draw_w as f32, draw_h as f32],
                                        _pad0: [0.0; 2],
                                        solid_rgba: [0.0; 4],
                                        mult_opacity: [1.0; 4],
                                        screen_flags: [0.0; 4],
                                        shader_kind: 1,
                                        flip_y: 0,
                                        _pad1: 0,
                                        _pad2: 0,
                                        homog_row0: [0.0; 4],
                                        homog_row1: [0.0; 4],
                                        homog_row2: [0.0; 4],
                                    };
                                    set_id(encoder, sel(c"setRenderPipelineState:"), pso);
                                    if active_has_stencil {
                                        set_id(
                                            encoder,
                                            sel(c"setDepthStencilState:"),
                                            backend.stencil_disabled,
                                        );
                                    }
                                    set_uint(encoder, sel(c"setCullMode:"), MTL_CULL_MODE_NONE);
                                    set_sc(encoder, sel(c"setScissorRect:"), mtl_sc);
                                    set_buf(encoder, sel(c"setVertexBuffer:offset:atIndex:"), vb, v_off, 0);
                                    set_buf(encoder, sel(c"setVertexBuffer:offset:atIndex:"), vb, v_off, 1);
                                    set_bytes(
                                        encoder,
                                        sel(c"setVertexBytes:length:atIndex:"),
                                        &uni as *const _ as *const c_void,
                                        std::mem::size_of::<MeshUniforms>(),
                                        2,
                                    );
                                    set_bytes(
                                        encoder,
                                        sel(c"setFragmentBytes:length:atIndex:"),
                                        &uni as *const _ as *const c_void,
                                        std::mem::size_of::<MeshUniforms>(),
                                        2,
                                    );
                                    set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), backend.dummy_tex, 0);
                                    set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), backend.dummy_tex, 1);
                                    set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), backend.dummy_tex, 2);
                                    set_samp(encoder, sel(c"setFragmentSamplerState:atIndex:"), backend.sampler_nearest, 0);
                                    set_samp(encoder, sel(c"setFragmentSamplerState:atIndex:"), backend.sampler_bilinear, 1);
                                    draw_indexed(
                                        encoder,
                                        sel(c"drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:"),
                                        MTL_PRIMITIVE_TYPE_TRIANGLE,
                                        6,
                                        MTL_INDEX_TYPE_UINT32,
                                        ib,
                                        i_off,
                                    );
                                }
                            }
                        }
                    }
                }
                LowOp::ClearStencil => {
                    if matches!(active_pass, PassTarget::Mask) {
                        continue;
                    }
                    let Some((s, hs)) = open_pass(
                        backend,
                        &mut encoder,
                        active_pass,
                        false,
                        true,
                        is_last_pass_start && matches!(active_pass, PassTarget::Root),
                    ) else {
                        close_encoder(&mut encoder);
                        return false;
                    };
                    active_samples = s;
                    active_has_stencil = hs;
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
                    if encoder.is_null() {
                        continue;
                    }
                    let (pos_buf, pos_off, uv_buf, uv_off, idx_buf, idx_off, idx_count) =
                        match source {
                            TriSource::CachedMesh(id) => {
                                let Some(m) = backend.meshes.get(&id) else { continue };
                                if m.pos_buf.is_null()
                                    || m.uv_buf.is_null()
                                    || m.idx_buf.is_null()
                                    || m.idx_count == 0
                                {
                                    continue;
                                }
                                (m.pos_buf, 0, m.uv_buf, 0, m.idx_buf, 0, m.idx_count as usize)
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
                                let uv_slice = if uv_len > 0 {
                                    &scratch.floats[uv_offset..uv_offset + uv_len]
                                } else {
                                    &scratch.floats[pos_offset..pos_offset + pos_len]
                                };
                                let uv_bytes = std::slice::from_raw_parts(
                                    uv_slice.as_ptr() as *const u8,
                                    uv_slice.len() * 4,
                                );
                                let idx_bytes = std::slice::from_raw_parts(
                                    scratch.indices[idx_offset..].as_ptr() as *const u8,
                                    idx_len * 4,
                                );
                                let (Some((pb, po)), Some((ub, uo)), Some((ib, io))) = (
                                    backend.alloc_upload_bytes(pos_bytes),
                                    backend.alloc_upload_bytes(uv_bytes),
                                    backend.alloc_upload_bytes(idx_bytes),
                                ) else {
                                    continue;
                                };
                                (pb, po, ub, uo, ib, io, idx_len)
                            }
                        };

                    let (tex0, samp0) = if texture_id != 0 {
                        let Some(te) = backend.textures.get(&texture_id) else { continue };
                        (te.tex, backend.sampler_for(te, nearest_mag))
                    } else {
                        (backend.dummy_tex, backend.sampler_nearest)
                    };

                    let blend_code = match blend {
                        HwBlend::SourceOver => 1,
                        HwBlend::CubismAdd => 2,
                        HwBlend::CubismMultiply => 3,
                    };
                    let Some(pso) = backend.pipeline_for(PipelineKey {
                        program: 0,
                        samples: active_samples,
                        stencil_attached: active_has_stencil,
                        blend: blend_code,
                        color_write,
                    }) else {
                        continue;
                    };

                    let (shader_kind, solid_rgba, surf_tex, flip_y, h0, h1, h2) = match shader {
                        MeshShaderMode::Textured => (
                            0,
                            [0.0; 4],
                            backend.dummy_tex,
                            0,
                            [0.0; 4],
                            [0.0; 4],
                            [0.0; 4],
                        ),
                        MeshShaderMode::SolidColor(rgba) => (
                            1,
                            rgba,
                            backend.dummy_tex,
                            0,
                            [0.0; 4],
                            [0.0; 4],
                            [0.0; 4],
                        ),
                        MeshShaderMode::MaskAlpha => (
                            2,
                            [0.0; 4],
                            backend.dummy_tex,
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
                            let ext = u32::try_from(surface_tex)
                                .ok()
                                .and_then(|id| backend.textures.get(&id))
                                .map(|e| e.tex)
                                .unwrap_or(surface_tex as Id);
                            if ext.is_null() {
                                continue;
                            }
                            (
                                3,
                                [0.0; 4],
                                ext,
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

                    let mask_flag = match mask {
                        MaskSampling::None => 0.0,
                        MaskSampling::Normal => 1.0,
                        MaskSampling::Inverted => 2.0,
                    };
                    let mask_tex = if !backend.mask_offscreen.color_tex.is_null()
                        && !matches!(active_pass, PassTarget::Mask)
                    {
                        backend.mask_offscreen.color_tex
                    } else {
                        backend.dummy_tex
                    };

                    let uni = MeshUniforms {
                        transform,
                        target_size: [draw_w as f32, draw_h as f32],
                        _pad0: [0.0; 2],
                        solid_rgba,
                        mult_opacity: [multiply[0], multiply[1], multiply[2], opacity],
                        screen_flags: [screen[0], screen[1], screen[2], mask_flag],
                        shader_kind,
                        flip_y,
                        _pad1: 0,
                        _pad2: 0,
                        homog_row0: h0,
                        homog_row1: h1,
                        homog_row2: h2,
                    };

                    let Some(mtl_sc) = clamp_scissor(scissor, draw_w, draw_h) else {
                        continue;
                    };
                    set_id(encoder, sel(c"setRenderPipelineState:"), pso);
                    if active_has_stencil {
                        let (ds_state, st_ref) = match stencil {
                            StencilMode::Disabled => (backend.stencil_disabled, 0),
                            StencilMode::WriteOne => (backend.stencil_write_one, 1),
                            StencilMode::TestEqualOne => (backend.stencil_test_one, 1),
                        };
                        set_id(encoder, sel(c"setDepthStencilState:"), ds_state);
                        set_u32(encoder, sel(c"setStencilReferenceValue:"), st_ref);
                    }
                    set_uint(
                        encoder,
                        sel(c"setCullMode:"),
                        match cull {
                            CullMode::None => MTL_CULL_MODE_NONE,
                            CullMode::BackCcwFront => MTL_CULL_MODE_BACK,
                            CullMode::FrontCwFront => MTL_CULL_MODE_FRONT,
                        },
                    );
                    set_sc(encoder, sel(c"setScissorRect:"), mtl_sc);
                    set_buf(
                        encoder,
                        sel(c"setVertexBuffer:offset:atIndex:"),
                        pos_buf,
                        pos_off,
                        0,
                    );
                    set_buf(
                        encoder,
                        sel(c"setVertexBuffer:offset:atIndex:"),
                        uv_buf,
                        uv_off,
                        1,
                    );
                    set_bytes(
                        encoder,
                        sel(c"setVertexBytes:length:atIndex:"),
                        &uni as *const _ as *const c_void,
                        std::mem::size_of::<MeshUniforms>(),
                        2,
                    );
                    set_bytes(
                        encoder,
                        sel(c"setFragmentBytes:length:atIndex:"),
                        &uni as *const _ as *const c_void,
                        std::mem::size_of::<MeshUniforms>(),
                        2,
                    );
                    set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), tex0, 0);
                    set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), mask_tex, 1);
                    set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), surf_tex, 2);
                    set_samp(encoder, sel(c"setFragmentSamplerState:atIndex:"), samp0, 0);
                    set_samp(
                        encoder,
                        sel(c"setFragmentSamplerState:atIndex:"),
                        backend.sampler_bilinear,
                        1,
                    );
                    draw_indexed(
                        encoder,
                        sel(c"drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:"),
                        MTL_PRIMITIVE_TYPE_TRIANGLE,
                        idx_count,
                        MTL_INDEX_TYPE_UINT32,
                        idx_buf,
                        idx_off,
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
                    if matches!(dst, PassTarget::Layer(d) if d == src_depth) {
                        continue;
                    }
                    close_encoder(&mut encoder);
                    if src_depth as usize >= backend.layers.len()
                        || !backend.ensure_snapshot(draw_w, draw_h)
                    {
                        continue;
                    }
                    let (dst_single_tex, dst_w, dst_h) = match dst {
                        PassTarget::Root => {
                            root_touched = true;
                            if target.effective_scale > 1 {
                                (
                                    target.ssaa_color_tex,
                                    target.capacity_width * target.effective_scale,
                                    target.capacity_height * target.effective_scale,
                                )
                            } else {
                                // Note: if MSAA is active, earlier Root passes used StoreAndMultisampleResolve into target.resolve_tex!
                                (target.resolve_tex, target.capacity_width, target.capacity_height)
                            }
                        }
                        PassTarget::Layer(d) => {
                            if d as usize >= backend.layers.len() {
                                continue;
                            }
                            let l = &backend.layers[d as usize];
                            (l.color_tex, l.width, l.height)
                        }
                        PassTarget::Mask => continue,
                    };
                    let bound_w = draw_w.min(dst_w).min(backend.snapshot_w);
                    let bound_h = draw_h.min(dst_h).min(backend.snapshot_h);
                    let Some(mtl_sc) = clamp_scissor(scissor, bound_w, bound_h) else {
                        continue;
                    };
                    let blit = get_id(cmd_buf, sel(c"blitCommandEncoder"));
                    if !blit.is_null() {
                        let origin = MTLOrigin {
                            x: mtl_sc.x,
                            y: mtl_sc.y,
                            z: 0,
                        };
                        let size = MTLSize {
                            width: mtl_sc.width,
                            height: mtl_sc.height,
                            depth: 1,
                        };
                        blit_copy(
                            blit,
                            sel(c"copyFromTexture:sourceSlice:sourceLevel:sourceOrigin:sourceSize:toTexture:destinationSlice:destinationLevel:destinationOrigin:"),
                            dst_single_tex,
                            0,
                            0,
                            origin,
                            size,
                            backend.snapshot_tex,
                            0,
                            0,
                            origin,
                        );
                        call0(blit, sel(c"endEncoding"));
                    }

                    active_pass = dst;
                    let Some((s, hs)) = open_pass(
                        backend,
                        &mut encoder,
                        dst,
                        false,
                        false,
                        is_last_pass_start && matches!(dst, PassTarget::Root),
                    ) else {
                        return false;
                    };
                    active_samples = s;
                    active_has_stencil = hs;

                    let Some(pso) = backend.pipeline_for(PipelineKey {
                        program: 1,
                        samples: active_samples,
                        stencil_attached: active_has_stencil,
                        blend: 0,
                        color_write: true,
                    }) else {
                        continue;
                    };
                    let src_tex = backend.layers[src_depth as usize].color_tex;
                    let mask_tex = if !backend.mask_offscreen.color_tex.is_null() {
                        backend.mask_offscreen.color_tex
                    } else {
                        backend.dummy_tex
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
                    set_id(encoder, sel(c"setRenderPipelineState:"), pso);
                    if active_has_stencil {
                        set_id(
                            encoder,
                            sel(c"setDepthStencilState:"),
                            backend.stencil_disabled,
                        );
                    }
                    set_uint(encoder, sel(c"setCullMode:"), MTL_CULL_MODE_NONE);
                    set_sc(encoder, sel(c"setScissorRect:"), mtl_sc);
                    set_bytes(
                        encoder,
                        sel(c"setFragmentBytes:length:atIndex:"),
                        &uni as *const _ as *const c_void,
                        std::mem::size_of::<CompositeUniforms>(),
                        0,
                    );
                    set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), src_tex, 0);
                    set_tex(
                        encoder,
                        sel(c"setFragmentTexture:atIndex:"),
                        backend.snapshot_tex,
                        1,
                    );
                    set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), mask_tex, 2);
                    draw_prims(
                        encoder,
                        sel(c"drawPrimitives:vertexStart:vertexCount:"),
                        MTL_PRIMITIVE_TYPE_TRIANGLE,
                        0,
                        3,
                    );
                }
            }
        }

        close_encoder(&mut encoder);

        // 2x SSAA box-filter resolve into `target.resolve_tex` when supersampling is active.
        if root_touched && scale == 2 && !target.ssaa_color_tex.is_null() {
            let rp_desc = new_f(cls(c"MTLRenderPassDescriptor"), sel(c"new"));
            let col_arr = get_id(rp_desc, sel(c"colorAttachments"));
            let col0 = get_at(col_arr, sel(c"objectAtIndexedSubscript:"), 0);
            set_id(col0, sel(c"setTexture:"), target.resolve_tex);
            set_uint(col0, sel(c"setLoadAction:"), MTL_LOAD_ACTION_CLEAR);
            set_clear_col(
                col0,
                sel(c"setClearColor:"),
                MTLClearColor {
                    red: 0.0,
                    green: 0.0,
                    blue: 0.0,
                    alpha: 0.0,
                },
            );
            set_uint(col0, sel(c"setStoreAction:"), MTL_STORE_ACTION_STORE);
            let ds_enc = enc_with_desc(
                cmd_buf,
                sel(c"renderCommandEncoderWithDescriptor:"),
                rp_desc,
            );
            release_obj(rp_desc);
            if !ds_enc.is_null() {
                let out_w = width.max(1);
                let out_h = height.max(1);
                set_vp(
                    ds_enc,
                    sel(c"setViewport:"),
                    MTLViewport {
                        origin_x: 0.0,
                        origin_y: 0.0,
                        width: out_w as f64,
                        height: out_h as f64,
                        znear: 0.0,
                        zfar: 1.0,
                    },
                );
                if let Some(pso) = backend.pipeline_for(PipelineKey {
                    program: 4,
                    samples: 1,
                    stencil_attached: false,
                    blend: 0,
                    color_write: true,
                }) {
                    let ssaa_cap_w = (target.capacity_width * 2) as f32;
                    let ssaa_cap_h = (target.capacity_height * 2) as f32;
                    let uni = DownsampleUniforms {
                        inv_src_size: [1.0 / ssaa_cap_w, 1.0 / ssaa_cap_h],
                        _pad: [0.0; 2],
                    };
                    set_id(ds_enc, sel(c"setRenderPipelineState:"), pso);
                    set_bytes(
                        ds_enc,
                        sel(c"setFragmentBytes:length:atIndex:"),
                        &uni as *const _ as *const c_void,
                        std::mem::size_of::<DownsampleUniforms>(),
                        0,
                    );
                    set_tex(
                        ds_enc,
                        sel(c"setFragmentTexture:atIndex:"),
                        target.ssaa_color_tex,
                        0,
                    );
                    set_samp(
                        ds_enc,
                        sel(c"setFragmentSamplerState:atIndex:"),
                        backend.sampler_bilinear,
                        0,
                    );
                    draw_prims(
                        ds_enc,
                        sel(c"drawPrimitives:vertexStart:vertexCount:"),
                        MTL_PRIMITIVE_TYPE_TRIANGLE,
                        0,
                        3,
                    );
                }
                call0(ds_enc, sel(c"endEncoding"));
            }
        }

        backend.tag_used_pages(cmd_buf);
        release_obj(target.last_cmd_buf);
        target.last_cmd_buf = retain_obj(cmd_buf);
        call0(cmd_buf, sel(c"commit"));
    }
    true
}

#[cfg(all(test, target_os = "macos", feature = "gpu-software"))]
mod tests {
    use super::*;
    use crate::gpu::{
        software::SoftwareBackend, GpuBackend, GpuEngine, BACKEND_METAL, CMD_BEGIN_GROUP,
        CMD_DRAW_LEAF, CMD_END_GROUP, CMD_TEXTURE_QUAD, FILTER_NEAREST, FILTER_TRILINEAR,
        PIXEL_RGBA8_PREMUL, PIXEL_RGBA8_STRAIGHT, QUAD_FLAG_NEAREST_MAG,
    };

    #[link(name = "Metal", kind = "framework")]
    extern "C" {
        fn MTLCreateSystemDefaultDevice() -> Id;
    }

    fn push_leaf(
        words: &mut Vec<u32>,
        mesh_id: u32,
        texture_id: u32,
        blend_mode: u32,
        opacity: f32,
        masks: &[(u32, u32)],
    ) {
        words.push(CMD_DRAW_LEAF);
        words.push(mesh_id);
        words.push(texture_id);
        words.push(blend_mode);
        words.push(0);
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
    fn metal_uniform_struct_sizes_match_msl_abi() {
        assert_eq!(std::mem::size_of::<MeshUniforms>(), 144);
        assert_eq!(std::mem::size_of::<CompositeUniforms>(), 48);
        assert_eq!(std::mem::size_of::<DownsampleUniforms>(), 16);
    }

    #[test]
    fn metal_hardware_masks_groups_msaa_ssaa_and_software_parity() {
        let _pool = AutoreleasePool::new();
        unsafe {
            let device = MTLCreateSystemDefaultDevice();
            if device.is_null() {
                return;
            }
            let get_id: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
            let queue = get_id(device, sel(c"newCommandQueue"));
            if queue.is_null() {
                release_obj(device);
                return;
            }

            let backend = MetalBackend::new(device as u64, queue as u64)
                .expect("MetalBackend::new must succeed on macOS Metal device");
            assert_eq!(backend.backend_kind(), BACKEND_METAL);
            assert!(!backend.adapter_name_cstr().to_bytes().is_empty());

            let mut mtl = GpuEngine::new(backend);
            let mut sw = GpuEngine::new(SoftwareBackend::new());

            let mut red = vec![0u8; 16 * 16 * 4];
            let mut blue = vec![0u8; 16 * 16 * 4];
            let mut mask = vec![0u8; 16 * 16 * 4];
            for i in 0..(16 * 16) {
                red[i * 4..i * 4 + 4].copy_from_slice(&[220, 40, 60, 255]);
                blue[i * 4..i * 4 + 4].copy_from_slice(&[40, 120, 240, 255]);
                let a = if (i % 16) < 8 { 255 } else { 0 };
                mask[i * 4..i * 4 + 4].copy_from_slice(&[255, 255, 255, a]);
            }

            let m_red = mtl.upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR).unwrap();
            let m_blue = mtl.upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR).unwrap();
            let m_mask = mtl.upload_texture(Some(&mask), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
            let s_red = sw.upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR).unwrap();
            let s_blue = sw.upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR).unwrap();
            let s_mask = sw.upload_texture(Some(&mask), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();

            let patch = [220u8, 40, 60, 255].repeat(16);
            assert!(mtl.update_texture(m_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
            assert!(sw.update_texture(s_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));

            let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
            let idx = [0u32, 2, 1, 1, 2, 3];
            let full_pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
            assert!(mtl.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(mtl.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));

            let mut mtl_tgt = mtl.backend.create_target().unwrap();
            let mut sw_tgt = sw.backend.create_target().unwrap();

            for &(w, h, samples, scale) in &[
                (64u32, 64u32, 0u32, 1u32),
                (64, 64, 4, 1),
                (64, 64, 0, 2),
                (113, 97, 4, 1),
            ] {
                let info = mtl.backend.ensure_target(&mut mtl_tgt, w, h, samples, scale).unwrap();
                let _ = sw.backend.ensure_target(&mut sw_tgt, w, h, 0, info.effective_scale);

                let build_cmds = |t_r: u32, t_b: u32, t_m: u32| {
                    let mut cmds = Vec::new();
                    push_leaf(&mut cmds, 1, t_r, 0, 1.0, &[]);
                    cmds.extend_from_slice(&[CMD_BEGIN_GROUP, 10, 0, 0]);
                    cmds.push(0.85f32.to_bits());
                    cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
                    cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
                    cmds.extend_from_slice(&[1, 1, t_m]);
                    push_leaf(&mut cmds, 2, t_b, 0, 1.0, &[]);
                    cmds.push(CMD_END_GROUP);
                    cmds
                };

                assert!(mtl.draw_canvas_scene(&mut mtl_tgt, info.effective_scale, w, h, [1.0, 0.0, 1.0, 0.0], &build_cmds(m_red, m_blue, m_mask)));
                assert!(sw.draw_canvas_scene(&mut sw_tgt, info.effective_scale, w, h, [1.0, 0.0, 1.0, 0.0], &build_cmds(s_red, s_blue, s_mask)));

                let mut m_px = vec![0u8; (w * h * 4) as usize];
                let mut s_px = vec![0u8; (w * h * 4) as usize];
                assert!(mtl.backend.read_target_pixels(&mut mtl_tgt, w, h, &mut m_px));
                assert!(sw.backend.read_target_pixels(&mut sw_tgt, w, h, &mut s_px));

                for &(px, py) in &[(20usize, 20usize), (44, 20), (2, 2)] {
                    let off = (py * (w as usize) + px) * 4;
                    for c in 0..4 {
                        let diff = (m_px[off + c] as i32 - s_px[off + c] as i32).abs();
                        assert!(
                            diff <= 4,
                            "Metal ({w}x{h} s={samples} sc={scale}) pixel ({px},{py}) ch {c}: mtl={:?} sw={:?}",
                            &m_px[off..off + 4],
                            &s_px[off..off + 4]
                        );
                    }
                }
            }

            // Exercise clipped TextureQuad, empty ops, and OOB/self-feedback CompositeLayer guards
            let green_patch = [0u8, 255, 0, 255].repeat(4);
            let m_paint = mtl.upload_texture(None, 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST).unwrap();
            assert!(mtl.update_texture(m_paint, 0, 0, 2, 2, &green_patch, PIXEL_RGBA8_PREMUL));
            let _ = mtl.backend.ensure_target(&mut mtl_tgt, 32, 32, 0, 1).unwrap();
            let mut quad_cmds = Vec::new();
            quad_cmds.extend_from_slice(&[CMD_TEXTURE_QUAD, m_paint, QUAD_FLAG_NEAREST_MAG, 1.0f32.to_bits()]);
            for &v in &[0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0] { quad_cmds.push(v.to_bits()); }
            for &v in &[0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0] { quad_cmds.push(v.to_bits()); }
            quad_cmds.push(1);
            for &v in &[12.0f32, 12.0, 15.0, 15.0] { quad_cmds.push(v.to_bits()); }
            assert!(mtl.draw_canvas_scene(&mut mtl_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &quad_cmds));

            // Empty ops & OOB scissor & self-feedback CompositeLayer must never crash Metal
            let scratch = FrameScratch::default();
            assert!(mtl.backend.execute_frame(&mut mtl_tgt, 32, 32, &scratch, &[]));
            assert!(!mtl.backend.execute_frame(&mut mtl_tgt, 10000, 32, &scratch, &[]));
            let bad_ops = [
                LowOp::CompositeLayer {
                    src_depth: 0,
                    dst: PassTarget::Layer(0),
                    scissor: [0, 0, 32, 32],
                    color_mode: 0,
                    alpha_mode: 0,
                    opacity: 1.0,
                    multiply: [1.0; 3],
                    screen: [0.0; 3],
                    mask: MaskSampling::None,
                },
                LowOp::CompositeLayer {
                    src_depth: 0,
                    dst: PassTarget::Root,
                    scissor: [999, 999, 32, 32],
                    color_mode: 0,
                    alpha_mode: 0,
                    opacity: 1.0,
                    multiply: [1.0; 3],
                    screen: [0.0; 3],
                    mask: MaskSampling::None,
                },
            ];
            assert!(mtl.backend.execute_frame(&mut mtl_tgt, 32, 32, &scratch, &bad_ops));

            mtl.backend.destroy_target(mtl_tgt);
            sw.backend.destroy_target(sw_tgt);
            drop(mtl);
            release_obj(queue);
            release_obj(device);
        }
    }
}
