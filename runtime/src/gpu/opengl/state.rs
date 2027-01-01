//! GLSL shader sources, host GL state guards, program wrappers, and GPU resource helpers.

use super::sys::*;
use std::ffi::c_char;
use std::marker::PhantomData;
use std::ptr;

// ---------------------------------------------------------------------------
// GLSL 330 core / GLSL 300 es shader sources.
//
// Coordinate convention:
// Canvas space is y-down (`0..height`), and OpenGL FBO textures store framebuffer row 0 at
// texture coordinate `v = 0` (which is also the first row returned by `glReadPixels`).
// By mapping canvas `px.y` directly to `ndc.y = px.y / target_size.y * 2.0 - 1.0` (no y-flip):
//   - canvas top (`py = 0`) maps to FBO row `0` (`v = 0`), matching top-down textures & host
//     blitters (`v = 0` at top of screen, Skia `kTopLeft_GrSurfaceOrigin`),
//   - `glScissor(x, y, w, h)` uses canvas `[x, y, w, h]` directly without `height` arithmetic,
//   - `glReadPixels(0, 0, w, h, ...)` produces top-down premultiplied RGBA8 with zero CPU flip,
//   - `texelFetch(..., ivec2(gl_FragCoord.xy), 0)` indexes canvas `(x, y)` directly,
//   - winding in window space matches `software.rs`'s `area`, where `area < 0` is `GL_CW`
//     (front for `BackCcwFront`) and `area > 0` is `GL_CCW` (back for `BackCcwFront`).
// ---------------------------------------------------------------------------

pub(super) const GLSL_HEADER_CORE: &str = "#version 330 core\n";
pub(super) const GLSL_HEADER_ES: &str =
    "#version 300 es\nprecision highp float;\nprecision highp int;\nprecision highp sampler2D;\n";

pub(super) const MESH_VS_BODY: &str = r#"
layout(location = 0) in vec2 a_pos;
layout(location = 1) in vec2 a_uv;

uniform vec4 u_transform;
uniform vec2 u_target_size;

out vec2 v_uv;
out vec2 v_raw_pos;

void main() {
    vec2 px = vec2(
        u_transform.x * a_pos.x + u_transform.y,
        u_transform.z * a_pos.y + u_transform.w
    );
    gl_Position = vec4(
        px.x / u_target_size.x * 2.0 - 1.0,
        px.y / u_target_size.y * 2.0 - 1.0,
        0.0,
        1.0
    );
    v_uv = a_uv;
    v_raw_pos = a_pos;
}
"#;

pub(super) const MESH_FS_BODY: &str = r#"
in vec2 v_uv;
in vec2 v_raw_pos;

uniform sampler2D u_tex0;
uniform sampler2D u_mask_tex;
uniform sampler2D u_surf_tex;

uniform vec4 u_solid_rgba;
uniform vec4 u_mult_opacity;
uniform vec4 u_screen_flags;
uniform ivec2 u_shader_flip;
uniform vec3 u_homog_row0;
uniform vec3 u_homog_row1;
uniform vec3 u_homog_row2;

layout(location = 0) out vec4 o_color;

void main() {
    int shader_kind = u_shader_flip.x;
    int flip_y = u_shader_flip.y;
    if (shader_kind == 1) {
        o_color = u_solid_rgba;
        return;
    }
    if (shader_kind == 2) {
        float a = texture(u_tex0, v_uv).a;
        if (a <= 0.0) discard;
        o_color = vec4(0.0, 0.0, 0.0, a);
        return;
    }
    if (shader_kind == 3) {
        float art_a = texture(u_tex0, v_uv).a;
        if (art_a <= 0.001) discard;
        vec3 rp = vec3(v_raw_pos, 1.0);
        vec3 p = vec3(
            dot(u_homog_row0, rp),
            dot(u_homog_row1, rp),
            dot(u_homog_row2, rp)
        );
        if (abs(p.z) < 1e-6) discard;
        vec2 suv = p.xy / p.z;
        if (flip_y != 0) suv.y = 1.0 - suv.y;
        vec4 ext = texture(u_surf_tex, clamp(suv, 0.0, 1.0));
        if (ext.a <= 0.0) discard;
        vec3 rgb = ext.rgb * u_mult_opacity.xyz;
        rgb += u_screen_flags.xyz * (ext.a - rgb);
        float scale = art_a * u_mult_opacity.w;
        int mm = int(u_screen_flags.w + 0.5);
        if (mm >= 1) {
            float m = texelFetch(u_mask_tex, ivec2(gl_FragCoord.xy), 0).a;
            scale *= (mm == 2) ? (1.0 - m) : m;
        }
        if (scale <= 0.0) discard;
        o_color = vec4(rgb * scale, ext.a * scale);
        return;
    }
    vec4 c = texture(u_tex0, v_uv);
    if (c.a <= 0.0) discard;
    vec3 rgb = c.rgb * u_mult_opacity.xyz;
    rgb += u_screen_flags.xyz * (c.a - rgb);
    float scale = u_mult_opacity.w;
    int mm = int(u_screen_flags.w + 0.5);
    if (mm >= 1) {
        float m = texelFetch(u_mask_tex, ivec2(gl_FragCoord.xy), 0).a;
        scale *= (mm == 2) ? (1.0 - m) : m;
    }
    if (scale <= 0.0) discard;
    o_color = vec4(rgb * scale, c.a * scale);
}
"#;

pub(super) const FULLSCREEN_VS_BODY: &str = r#"
void main() {
    int vid = gl_VertexID;
    vec2 corner = vec2(float((vid << 1) & 2), float(vid & 2));
    gl_Position = vec4(corner.x * 2.0 - 1.0, corner.y * 2.0 - 1.0, 0.0, 1.0);
}
"#;

pub(super) const COMPOSITE_FS_BODY: &str = r#"
uniform sampler2D u_layer_tex;
uniform sampler2D u_dest_tex;
uniform sampler2D u_mask_tex;

uniform ivec4 u_modes;
uniform vec4 u_mult_opacity;
uniform vec3 u_screen_col;

layout(location = 0) out vec4 o_color;

float lum3(vec3 c) { return 0.3 * c.r + 0.59 * c.g + 0.11 * c.b; }
vec3 clipColor3(vec3 c) {
    float l = lum3(c);
    float n = min(c.r, min(c.g, c.b));
    float x = max(c.r, max(c.g, c.b));
    if (n < 0.0) c = l + (c - l) * l / (l - n);
    if (x > 1.0) c = l + (c - l) * (1.0 - l) / (x - l);
    return c;
}
vec3 setLum3(vec3 c, float l) { return clipColor3(c + (l - lum3(c))); }
float sat3(vec3 c) { return max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b)); }
vec3 setSat3(vec3 c, float s) {
    float mn = min(c.r, min(c.g, c.b));
    float mx = max(c.r, max(c.g, c.b));
    return (mx > mn) ? (c - mn) * s / (mx - mn) : vec3(0.0);
}
float hardLightChannel(float base, float selector) {
    float doubled = 2.0 * selector - 1.0;
    return (selector <= 0.5) ? 2.0 * selector * base : base + doubled - base * doubled;
}
float softLightD(float x) {
    return (x <= 0.25) ? ((16.0 * x - 12.0) * x + 4.0) * x : sqrt(x);
}
float blendChannel(int colorMode, float b, float s) {
    if (colorMode == 1 || colorMode == 3 || colorMode == 4) return min(1.0, b + s);
    if (colorMode == 2 || colorMode == 6) return b * s;
    if (colorMode == 5) return min(b, s);
    if (colorMode == 7) return (b >= 1.0) ? 1.0 : ((s <= 0.0) ? 0.0 : 1.0 - min(1.0, (1.0 - b) / s));
    if (colorMode == 8) return max(0.0, b + s - 1.0);
    if (colorMode == 9) return max(b, s);
    if (colorMode == 10) return b + s - b * s;
    if (colorMode == 11) return (b <= 0.0) ? 0.0 : ((s >= 1.0) ? 1.0 : min(1.0, b / (1.0 - s)));
    if (colorMode == 12) return hardLightChannel(s, b);
    if (colorMode == 13) return (s <= 0.5) ? b - (1.0 - 2.0 * s) * b * (1.0 - b) : b + (2.0 * s - 1.0) * (softLightD(b) - b);
    if (colorMode == 14) return hardLightChannel(b, s);
    if (colorMode == 15) return clamp(b + 2.0 * s - 1.0, 0.0, 1.0);
    return s;
}
vec3 blendColor3(int colorMode, vec3 Cb, vec3 Cs) {
    if (colorMode == 16) return setLum3(setSat3(Cs, sat3(Cb)), lum3(Cb));
    if (colorMode == 17) return setLum3(Cs, lum3(Cb));
    return vec3(
        blendChannel(colorMode, Cb.r, Cs.r),
        blendChannel(colorMode, Cb.g, Cs.g),
        blendChannel(colorMode, Cb.b, Cs.b)
    );
}

void main() {
    int color_mode = u_modes.x;
    int alpha_mode = u_modes.y;
    int use_mask = u_modes.z;
    int invert_mask = u_modes.w;

    ivec2 px = ivec2(gl_FragCoord.xy);
    vec4 layer = texelFetch(u_layer_tex, px, 0);
    float layerScale = u_mult_opacity.w;
    if (use_mask != 0) {
        float cov = texelFetch(u_mask_tex, px, 0).a;
        layerScale *= (invert_mask != 0) ? (1.0 - cov) : cov;
    }
    layer *= layerScale;
    if (layer.a <= 0.0) discard;
    vec4 dest = texelFetch(u_dest_tex, px, 0);
    float srcA = layer.a;
    float dstA = dest.a;
    vec3 Cs = (srcA > 0.0) ? clamp(layer.rgb / srcA, 0.0, 1.0) : vec3(0.0);
    Cs = Cs * u_mult_opacity.xyz;
    Cs = Cs + u_screen_col - Cs * u_screen_col;
    vec3 Cb = (dstA > 0.0) ? clamp(dest.rgb / dstA, 0.0, 1.0) : vec3(0.0);
    vec4 outColor;
    if (color_mode == 1 || color_mode == 2 || (alpha_mode == 0 && color_mode == 0)) {
        vec3 srcPremul = Cs * srcA;
        if (color_mode == 0) {
            outColor = vec4(srcPremul + dest.rgb * (1.0 - srcA), srcA + dstA * (1.0 - srcA));
        } else if (color_mode == 1) {
            outColor = vec4(srcPremul + dest.rgb, dstA);
        } else {
            outColor = vec4(srcPremul * dest.rgb + dest.rgb * (1.0 - srcA), dstA);
        }
    } else {
        float p0 = srcA * dstA;
        if (alpha_mode == 3) p0 = min(srcA, dstA);
        else if (alpha_mode == 4) p0 = max(srcA + dstA - 1.0, 0.0);
        float w = (srcA > 0.0) ? p0 / srcA : 0.0;
        vec3 mixed = (1.0 - w) * Cs + w * blendColor3(color_mode, Cb, Cs);
        float Fa = 1.0;
        float Fb = 1.0 - srcA;
        if (alpha_mode == 1) { Fa = dstA; Fb = 1.0 - srcA; }
        else if (alpha_mode == 2) { Fa = 0.0; Fb = 1.0 - srcA; }
        else if (alpha_mode == 3) { Fa = 1.0; Fb = (dstA <= 0.0 || srcA >= dstA) ? 0.0 : 1.0 - srcA / dstA; }
        else if (alpha_mode == 4) { Fa = 1.0; Fb = (dstA <= 0.0) ? 0.0 : min(1.0, (1.0 - srcA) / dstA); }
        outColor = vec4(srcA * Fa * mixed + dstA * Fb * Cb, srcA * Fa + dstA * Fb);
    }
    o_color = clamp(outColor, 0.0, 1.0);
}
"#;

pub(super) const DOWNSAMPLE_FS_BODY: &str = r#"
uniform sampler2D u_tex0;
uniform vec2 u_inv_src_size;

layout(location = 0) out vec4 o_color;

void main() {
    vec2 uv = (floor(gl_FragCoord.xy) * 2.0 + 1.0) * u_inv_src_size;
    o_color = texture(u_tex0, uv);
}
"#;

// ---------------------------------------------------------------------------
// Host OpenGL State Save / Restore Guards
// ---------------------------------------------------------------------------

pub(super) struct FullStateGuard {
    gl: GlFns,
    is_gles: bool,
    draw_fbo: GLint,
    read_fbo: GLint,
    renderbuffer: GLint,
    vao: GLint,
    array_buf: GLint,
    pixel_unpack_buf: GLint,
    program: GLint,
    active_tex: GLint,
    tex2d_units: [GLint; 3],
    sampler_units: [GLint; 3],
    viewport: [GLint; 4],
    scissor_box: [GLint; 4],
    scissor_test: bool,
    blend: bool,
    blend_src_rgb: GLint,
    blend_dst_rgb: GLint,
    blend_src_alpha: GLint,
    blend_dst_alpha: GLint,
    blend_eq_rgb: GLint,
    blend_eq_alpha: GLint,
    cull_face: bool,
    cull_face_mode: GLint,
    front_face: GLint,
    depth_test: bool,
    depth_mask: bool,
    stencil_test: bool,
    stencil_func_f: GLint,
    stencil_ref_f: GLint,
    stencil_vmask_f: GLint,
    stencil_wmask_f: GLint,
    stencil_fail_f: GLint,
    stencil_dpfail_f: GLint,
    stencil_dppass_f: GLint,
    stencil_func_b: GLint,
    stencil_ref_b: GLint,
    stencil_vmask_b: GLint,
    stencil_wmask_b: GLint,
    stencil_fail_b: GLint,
    stencil_dpfail_b: GLint,
    stencil_dppass_b: GLint,
    color_mask: [GLboolean; 4],
    clear_color: [GLfloat; 4],
    clear_stencil: GLint,
    rasterizer_discard: bool,
    multisample: bool,
    sample_alpha_to_coverage: bool,
    sample_coverage: bool,
    sample_mask: bool,
    framebuffer_srgb: bool,
    color_logic_op: bool,
    polygon_mode: [GLint; 2],
    primitive_restart: bool,
    primitive_restart_fixed_index: bool,
}

impl FullStateGuard {
    pub(super) unsafe fn save(gl: GlFns, is_gles: bool) -> Self {
        let draw_fbo = gl.get_int(GL_DRAW_FRAMEBUFFER_BINDING);
        let read_fbo = gl.get_int(GL_READ_FRAMEBUFFER_BINDING);
        let renderbuffer = gl.get_int(GL_RENDERBUFFER_BINDING);
        let vao = gl.get_int(GL_VERTEX_ARRAY_BINDING);
        let array_buf = gl.get_int(GL_ARRAY_BUFFER_BINDING);
        let pixel_unpack_buf = gl.get_int(GL_PIXEL_UNPACK_BUFFER_BINDING);
        (gl.glBindBuffer)(GL_PIXEL_UNPACK_BUFFER, 0);
        let program = gl.get_int(GL_CURRENT_PROGRAM);
        let active_tex = gl.get_int(GL_ACTIVE_TEXTURE);

        let mut tex2d_units = [0; 3];
        let mut sampler_units = [0; 3];
        for i in 0..3 {
            (gl.glActiveTexture)(GL_TEXTURE0 + i as GLenum);
            tex2d_units[i] = gl.get_int(GL_TEXTURE_BINDING_2D);
            sampler_units[i] = gl.get_int(GL_SAMPLER_BINDING);
        }

        let mut viewport = [0; 4];
        (gl.glGetIntegerv)(GL_VIEWPORT, viewport.as_mut_ptr());
        let mut scissor_box = [0; 4];
        (gl.glGetIntegerv)(GL_SCISSOR_BOX, scissor_box.as_mut_ptr());
        let scissor_test = (gl.glIsEnabled)(GL_SCISSOR_TEST) != 0;

        let blend = (gl.glIsEnabled)(GL_BLEND) != 0;
        let blend_src_rgb = gl.get_int(GL_BLEND_SRC_RGB);
        let blend_dst_rgb = gl.get_int(GL_BLEND_DST_RGB);
        let blend_src_alpha = gl.get_int(GL_BLEND_SRC_ALPHA);
        let blend_dst_alpha = gl.get_int(GL_BLEND_DST_ALPHA);
        let blend_eq_rgb = gl.get_int(GL_BLEND_EQUATION_RGB);
        let blend_eq_alpha = gl.get_int(GL_BLEND_EQUATION_ALPHA);

        let cull_face = (gl.glIsEnabled)(GL_CULL_FACE) != 0;
        let cull_face_mode = gl.get_int(GL_CULL_FACE_MODE);
        let front_face = gl.get_int(GL_FRONT_FACE);

        let depth_test = (gl.glIsEnabled)(GL_DEPTH_TEST) != 0;
        let depth_mask = gl.get_bool(GL_DEPTH_WRITEMASK);

        let stencil_test = (gl.glIsEnabled)(GL_STENCIL_TEST) != 0;
        let stencil_func_f = gl.get_int(GL_STENCIL_FUNC);
        let stencil_ref_f = gl.get_int(GL_STENCIL_REF);
        let stencil_vmask_f = gl.get_int(GL_STENCIL_VALUE_MASK);
        let stencil_wmask_f = gl.get_int(GL_STENCIL_WRITEMASK);
        let stencil_fail_f = gl.get_int(GL_STENCIL_FAIL);
        let stencil_dpfail_f = gl.get_int(GL_STENCIL_PASS_DEPTH_FAIL);
        let stencil_dppass_f = gl.get_int(GL_STENCIL_PASS_DEPTH_PASS);

        let stencil_func_b = gl.get_int(GL_STENCIL_BACK_FUNC);
        let stencil_ref_b = gl.get_int(GL_STENCIL_BACK_REF);
        let stencil_vmask_b = gl.get_int(GL_STENCIL_BACK_VALUE_MASK);
        let stencil_wmask_b = gl.get_int(GL_STENCIL_BACK_WRITEMASK);
        let stencil_fail_b = gl.get_int(GL_STENCIL_BACK_FAIL);
        let stencil_dpfail_b = gl.get_int(GL_STENCIL_BACK_PASS_DEPTH_FAIL);
        let stencil_dppass_b = gl.get_int(GL_STENCIL_BACK_PASS_DEPTH_PASS);

        let mut color_mask = [1; 4];
        (gl.glGetBooleanv)(GL_COLOR_WRITEMASK, color_mask.as_mut_ptr());
        let mut clear_color = [0.0; 4];
        (gl.glGetFloatv)(GL_COLOR_CLEAR_VALUE, clear_color.as_mut_ptr());
        let clear_stencil = gl.get_int(GL_STENCIL_CLEAR_VALUE);

        let rasterizer_discard = (gl.glIsEnabled)(GL_RASTERIZER_DISCARD) != 0;
        if rasterizer_discard {
            (gl.glDisable)(GL_RASTERIZER_DISCARD);
        }
        let multisample = if !is_gles {
            (gl.glIsEnabled)(GL_MULTISAMPLE) != 0
        } else {
            false
        };
        let sample_alpha_to_coverage = (gl.glIsEnabled)(GL_SAMPLE_ALPHA_TO_COVERAGE) != 0;
        if sample_alpha_to_coverage {
            (gl.glDisable)(GL_SAMPLE_ALPHA_TO_COVERAGE);
        }
        let sample_coverage = (gl.glIsEnabled)(GL_SAMPLE_COVERAGE) != 0;
        if sample_coverage {
            (gl.glDisable)(GL_SAMPLE_COVERAGE);
        }
        let sample_mask = if !is_gles {
            let enabled = (gl.glIsEnabled)(GL_SAMPLE_MASK) != 0;
            if enabled {
                (gl.glDisable)(GL_SAMPLE_MASK);
            }
            enabled
        } else {
            false
        };

        let framebuffer_srgb = if !is_gles {
            let enabled = (gl.glIsEnabled)(GL_FRAMEBUFFER_SRGB) != 0;
            if enabled {
                (gl.glDisable)(GL_FRAMEBUFFER_SRGB);
            }
            enabled
        } else {
            false
        };

        let color_logic_op = if !is_gles {
            let enabled = (gl.glIsEnabled)(GL_COLOR_LOGIC_OP) != 0;
            if enabled {
                (gl.glDisable)(GL_COLOR_LOGIC_OP);
            }
            enabled
        } else {
            false
        };

        let mut polygon_mode = [GL_FILL as GLint; 2];
        if !is_gles {
            if let Some(gl_polygon_mode) = gl.glPolygonMode {
                (gl.glGetIntegerv)(GL_POLYGON_MODE, polygon_mode.as_mut_ptr());
                if polygon_mode[0] != GL_FILL as GLint || polygon_mode[1] != GL_FILL as GLint {
                    gl_polygon_mode(GL_FRONT_AND_BACK, GL_FILL);
                }
            }
        }
        const GL_PRIMITIVE_RESTART: GLenum = 0x8F9D;
        const GL_PRIMITIVE_RESTART_FIXED_INDEX: GLenum = 0x8D69;
        let primitive_restart = if !is_gles {
            let enabled = (gl.glIsEnabled)(GL_PRIMITIVE_RESTART) != 0;
            if enabled {
                (gl.glDisable)(GL_PRIMITIVE_RESTART);
            }
            enabled
        } else {
            false
        };
        let primitive_restart_fixed_index = if is_gles {
            let enabled = (gl.glIsEnabled)(GL_PRIMITIVE_RESTART_FIXED_INDEX) != 0;
            if enabled {
                (gl.glDisable)(GL_PRIMITIVE_RESTART_FIXED_INDEX);
            }
            enabled
        } else {
            false
        };

        Self {
            gl,
            is_gles,
            draw_fbo,
            read_fbo,
            renderbuffer,
            vao,
            array_buf,
            pixel_unpack_buf,
            program,
            active_tex,
            tex2d_units,
            sampler_units,
            viewport,
            scissor_box,
            scissor_test,
            blend,
            blend_src_rgb,
            blend_dst_rgb,
            blend_src_alpha,
            blend_dst_alpha,
            blend_eq_rgb,
            blend_eq_alpha,
            cull_face,
            cull_face_mode,
            front_face,
            depth_test,
            depth_mask,
            stencil_test,
            stencil_func_f,
            stencil_ref_f,
            stencil_vmask_f,
            stencil_wmask_f,
            stencil_fail_f,
            stencil_dpfail_f,
            stencil_dppass_f,
            stencil_func_b,
            stencil_ref_b,
            stencil_vmask_b,
            stencil_wmask_b,
            stencil_fail_b,
            stencil_dpfail_b,
            stencil_dppass_b,
            color_mask,
            clear_color,
            clear_stencil,
            rasterizer_discard,
            multisample,
            sample_alpha_to_coverage,
            sample_coverage,
            sample_mask,
            framebuffer_srgb,
            color_logic_op,
            polygon_mode,
            primitive_restart,
            primitive_restart_fixed_index,
        }
    }
}

impl Drop for FullStateGuard {
    fn drop(&mut self) {
        unsafe {
            let gl = &self.gl;
            if !self.is_gles {
                if self.multisample {
                    (gl.glEnable)(GL_MULTISAMPLE);
                } else {
                    (gl.glDisable)(GL_MULTISAMPLE);
                }
                if self.sample_mask {
                    (gl.glEnable)(GL_SAMPLE_MASK);
                }
                if self.framebuffer_srgb {
                    (gl.glEnable)(GL_FRAMEBUFFER_SRGB);
                }
                if self.color_logic_op {
                    (gl.glEnable)(GL_COLOR_LOGIC_OP);
                }
                if let Some(gl_polygon_mode) = gl.glPolygonMode {
                    if self.polygon_mode[0] != GL_FILL as GLint || self.polygon_mode[1] != GL_FILL as GLint {
                        gl_polygon_mode(GL_FRONT_AND_BACK, self.polygon_mode[0] as GLenum);
                    }
                }
                if self.primitive_restart {
                    (gl.glEnable)(0x8F9D);
                }
            } else if self.primitive_restart_fixed_index {
                (gl.glEnable)(0x8D69);
            }
            if self.rasterizer_discard {
                (gl.glEnable)(GL_RASTERIZER_DISCARD);
            }
            if self.sample_alpha_to_coverage {
                (gl.glEnable)(GL_SAMPLE_ALPHA_TO_COVERAGE);
            }
            if self.sample_coverage {
                (gl.glEnable)(GL_SAMPLE_COVERAGE);
            }
            (gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, self.draw_fbo as GLuint);
            (gl.glBindFramebuffer)(GL_READ_FRAMEBUFFER, self.read_fbo as GLuint);
            (gl.glBindRenderbuffer)(GL_RENDERBUFFER, self.renderbuffer as GLuint);
            (gl.glBindVertexArray)(self.vao as GLuint);
            (gl.glBindBuffer)(GL_ARRAY_BUFFER, self.array_buf as GLuint);
            (gl.glBindBuffer)(GL_PIXEL_UNPACK_BUFFER, self.pixel_unpack_buf as GLuint);
            (gl.glUseProgram)(self.program as GLuint);

            for i in 0..3 {
                (gl.glActiveTexture)(GL_TEXTURE0 + i as GLenum);
                (gl.glBindTexture)(GL_TEXTURE_2D, self.tex2d_units[i] as GLuint);
                (gl.glBindSampler)(i as GLuint, self.sampler_units[i] as GLuint);
            }
            (gl.glActiveTexture)(self.active_tex as GLenum);

            (gl.glViewport)(
                self.viewport[0],
                self.viewport[1],
                self.viewport[2],
                self.viewport[3],
            );
            (gl.glScissor)(
                self.scissor_box[0],
                self.scissor_box[1],
                self.scissor_box[2],
                self.scissor_box[3],
            );
            if self.scissor_test {
                (gl.glEnable)(GL_SCISSOR_TEST);
            } else {
                (gl.glDisable)(GL_SCISSOR_TEST);
            }

            if self.blend {
                (gl.glEnable)(GL_BLEND);
            } else {
                (gl.glDisable)(GL_BLEND);
            }
            (gl.glBlendEquationSeparate)(
                self.blend_eq_rgb as GLenum,
                self.blend_eq_alpha as GLenum,
            );
            (gl.glBlendFuncSeparate)(
                self.blend_src_rgb as GLenum,
                self.blend_dst_rgb as GLenum,
                self.blend_src_alpha as GLenum,
                self.blend_dst_alpha as GLenum,
            );

            if self.cull_face {
                (gl.glEnable)(GL_CULL_FACE);
            } else {
                (gl.glDisable)(GL_CULL_FACE);
            }
            (gl.glCullFace)(self.cull_face_mode as GLenum);
            (gl.glFrontFace)(self.front_face as GLenum);

            if self.depth_test {
                (gl.glEnable)(GL_DEPTH_TEST);
            } else {
                (gl.glDisable)(GL_DEPTH_TEST);
            }
            (gl.glDepthMask)(if self.depth_mask { 1 } else { 0 });

            if self.stencil_test {
                (gl.glEnable)(GL_STENCIL_TEST);
            } else {
                (gl.glDisable)(GL_STENCIL_TEST);
            }
            (gl.glStencilFuncSeparate)(
                GL_FRONT,
                self.stencil_func_f as GLenum,
                self.stencil_ref_f,
                self.stencil_vmask_f as GLuint,
            );
            (gl.glStencilMaskSeparate)(GL_FRONT, self.stencil_wmask_f as GLuint);
            (gl.glStencilOpSeparate)(
                GL_FRONT,
                self.stencil_fail_f as GLenum,
                self.stencil_dpfail_f as GLenum,
                self.stencil_dppass_f as GLenum,
            );
            (gl.glStencilFuncSeparate)(
                GL_BACK,
                self.stencil_func_b as GLenum,
                self.stencil_ref_b,
                self.stencil_vmask_b as GLuint,
            );
            (gl.glStencilMaskSeparate)(GL_BACK, self.stencil_wmask_b as GLuint);
            (gl.glStencilOpSeparate)(
                GL_BACK,
                self.stencil_fail_b as GLenum,
                self.stencil_dpfail_b as GLenum,
                self.stencil_dppass_b as GLenum,
            );

            (gl.glColorMask)(
                self.color_mask[0],
                self.color_mask[1],
                self.color_mask[2],
                self.color_mask[3],
            );
            (gl.glClearColor)(
                self.clear_color[0],
                self.clear_color[1],
                self.clear_color[2],
                self.clear_color[3],
            );
            (gl.glClearStencil)(self.clear_stencil);
        }
    }
}

pub(super) struct TexUploadGuard {
    gl: GlFns,
    active_tex: GLint,
    tex2d: GLint,
    pixel_unpack_buf: GLint,
    unpack_align: GLint,
    unpack_row_len: GLint,
    unpack_skip_rows: GLint,
    unpack_skip_pixels: GLint,
}

impl TexUploadGuard {
    pub(super) unsafe fn save(gl: GlFns) -> Self {
        let active_tex = gl.get_int(GL_ACTIVE_TEXTURE);
        (gl.glActiveTexture)(GL_TEXTURE0);
        let tex2d = gl.get_int(GL_TEXTURE_BINDING_2D);
        let pixel_unpack_buf = gl.get_int(GL_PIXEL_UNPACK_BUFFER_BINDING);
        (gl.glBindBuffer)(GL_PIXEL_UNPACK_BUFFER, 0);
        let unpack_align = gl.get_int(GL_UNPACK_ALIGNMENT);
        let unpack_row_len = gl.get_int(GL_UNPACK_ROW_LENGTH);
        let unpack_skip_rows = gl.get_int(GL_UNPACK_SKIP_ROWS);
        let unpack_skip_pixels = gl.get_int(GL_UNPACK_SKIP_PIXELS);
        (gl.glPixelStorei)(GL_UNPACK_ALIGNMENT, 1);
        (gl.glPixelStorei)(GL_UNPACK_ROW_LENGTH, 0);
        (gl.glPixelStorei)(GL_UNPACK_SKIP_ROWS, 0);
        (gl.glPixelStorei)(GL_UNPACK_SKIP_PIXELS, 0);
        Self {
            gl,
            active_tex,
            tex2d,
            pixel_unpack_buf,
            unpack_align,
            unpack_row_len,
            unpack_skip_rows,
            unpack_skip_pixels,
        }
    }
}

impl Drop for TexUploadGuard {
    fn drop(&mut self) {
        unsafe {
            let gl = &self.gl;
            (gl.glPixelStorei)(GL_UNPACK_ALIGNMENT, self.unpack_align);
            (gl.glPixelStorei)(GL_UNPACK_ROW_LENGTH, self.unpack_row_len);
            (gl.glPixelStorei)(GL_UNPACK_SKIP_ROWS, self.unpack_skip_rows);
            (gl.glPixelStorei)(GL_UNPACK_SKIP_PIXELS, self.unpack_skip_pixels);
            (gl.glBindBuffer)(GL_PIXEL_UNPACK_BUFFER, self.pixel_unpack_buf as GLuint);
            (gl.glActiveTexture)(GL_TEXTURE0);
            (gl.glBindTexture)(GL_TEXTURE_2D, self.tex2d as GLuint);
            (gl.glActiveTexture)(self.active_tex as GLenum);
        }
    }
}

pub(super) struct ReadbackGuard {
    gl: GlFns,
    read_fbo: GLint,
    pixel_pack_buf: GLint,
    pack_align: GLint,
    pack_row_len: GLint,
    pack_skip_rows: GLint,
    pack_skip_pixels: GLint,
}

impl ReadbackGuard {
    pub(super) unsafe fn save(gl: GlFns) -> Self {
        let read_fbo = gl.get_int(GL_READ_FRAMEBUFFER_BINDING);
        let pixel_pack_buf = gl.get_int(GL_PIXEL_PACK_BUFFER_BINDING);
        (gl.glBindBuffer)(GL_PIXEL_PACK_BUFFER, 0);
        let pack_align = gl.get_int(GL_PACK_ALIGNMENT);
        let pack_row_len = gl.get_int(GL_PACK_ROW_LENGTH);
        let pack_skip_rows = gl.get_int(GL_PACK_SKIP_ROWS);
        let pack_skip_pixels = gl.get_int(GL_PACK_SKIP_PIXELS);
        (gl.glPixelStorei)(GL_PACK_ALIGNMENT, 1);
        (gl.glPixelStorei)(GL_PACK_ROW_LENGTH, 0);
        (gl.glPixelStorei)(GL_PACK_SKIP_ROWS, 0);
        (gl.glPixelStorei)(GL_PACK_SKIP_PIXELS, 0);
        Self {
            gl,
            read_fbo,
            pixel_pack_buf,
            pack_align,
            pack_row_len,
            pack_skip_rows,
            pack_skip_pixels,
        }
    }
}

impl Drop for ReadbackGuard {
    fn drop(&mut self) {
        unsafe {
            let gl = &self.gl;
            (gl.glPixelStorei)(GL_PACK_ALIGNMENT, self.pack_align);
            (gl.glPixelStorei)(GL_PACK_ROW_LENGTH, self.pack_row_len);
            (gl.glPixelStorei)(GL_PACK_SKIP_ROWS, self.pack_skip_rows);
            (gl.glPixelStorei)(GL_PACK_SKIP_PIXELS, self.pack_skip_pixels);
            (gl.glBindBuffer)(GL_PIXEL_PACK_BUFFER, self.pixel_pack_buf as GLuint);
            (gl.glBindFramebuffer)(GL_READ_FRAMEBUFFER, self.read_fbo as GLuint);
        }
    }
}

pub(super) struct BufferStateGuard {
    gl: GlFns,
    vao: GLint,
    array_buf: GLint,
}

impl BufferStateGuard {
    pub(super) unsafe fn save(gl: GlFns) -> Self {
        Self {
            gl,
            vao: gl.get_int(GL_VERTEX_ARRAY_BINDING),
            array_buf: gl.get_int(GL_ARRAY_BUFFER_BINDING),
        }
    }
}

impl Drop for BufferStateGuard {
    fn drop(&mut self) {
        unsafe {
            (self.gl.glBindVertexArray)(self.vao as GLuint);
            (self.gl.glBindBuffer)(GL_ARRAY_BUFFER, self.array_buf as GLuint);
        }
    }
}

pub(super) struct FboGuard {
    gl: GlFns,
    draw_fbo: GLint,
    read_fbo: GLint,
    renderbuffer: GLint,
    pixel_unpack_buf: GLint,
    active_tex: GLint,
    tex2d: GLint,
}

impl FboGuard {
    pub(super) unsafe fn save(gl: GlFns) -> Self {
        let draw_fbo = gl.get_int(GL_DRAW_FRAMEBUFFER_BINDING);
        let read_fbo = gl.get_int(GL_READ_FRAMEBUFFER_BINDING);
        let renderbuffer = gl.get_int(GL_RENDERBUFFER_BINDING);
        let pixel_unpack_buf = gl.get_int(GL_PIXEL_UNPACK_BUFFER_BINDING);
        (gl.glBindBuffer)(GL_PIXEL_UNPACK_BUFFER, 0);
        let active_tex = gl.get_int(GL_ACTIVE_TEXTURE);
        (gl.glActiveTexture)(GL_TEXTURE0);
        let tex2d = gl.get_int(GL_TEXTURE_BINDING_2D);
        Self {
            gl,
            draw_fbo,
            read_fbo,
            renderbuffer,
            pixel_unpack_buf,
            active_tex,
            tex2d,
        }
    }
}

impl Drop for FboGuard {
    fn drop(&mut self) {
        unsafe {
            let gl = &self.gl;
            (gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, self.draw_fbo as GLuint);
            (gl.glBindFramebuffer)(GL_READ_FRAMEBUFFER, self.read_fbo as GLuint);
            (gl.glBindRenderbuffer)(GL_RENDERBUFFER, self.renderbuffer as GLuint);
            (gl.glBindBuffer)(GL_PIXEL_UNPACK_BUFFER, self.pixel_unpack_buf as GLuint);
            (gl.glActiveTexture)(GL_TEXTURE0);
            (gl.glBindTexture)(GL_TEXTURE_2D, self.tex2d as GLuint);
            (gl.glActiveTexture)(self.active_tex as GLenum);
        }
    }
}

// ---------------------------------------------------------------------------
// Shader Program Wrappers & Uniform Locations
// ---------------------------------------------------------------------------

pub(super) struct MeshProgram {
    pub(super) prog: GLuint,
    pub(super) u_transform: GLint,
    pub(super) u_target_size: GLint,
    pub(super) u_solid_rgba: GLint,
    pub(super) u_mult_opacity: GLint,
    pub(super) u_screen_flags: GLint,
    pub(super) u_shader_flip: GLint,
    pub(super) u_homog_row0: GLint,
    pub(super) u_homog_row1: GLint,
    pub(super) u_homog_row2: GLint,
}

pub(super) struct CompositeProgram {
    pub(super) prog: GLuint,
    pub(super) u_modes: GLint,
    pub(super) u_mult_opacity: GLint,
    pub(super) u_screen_col: GLint,
}

pub(super) struct DownsampleProgram {
    pub(super) prog: GLuint,
    pub(super) u_inv_src_size: GLint,
}

// ---------------------------------------------------------------------------
// GPU Resources
// ---------------------------------------------------------------------------

pub(super) struct GlTextureEntry {
    pub(super) tex: GLuint,
    pub(super) width: u32,
    pub(super) height: u32,
    pub(super) mipmapped: bool,
    pub(super) filtering: i32,
}

pub(super) struct GlMesh {
    pub(super) vao: GLuint,
    pub(super) pos_vbo: GLuint,
    pub(super) uv_vbo: GLuint,
    pub(super) idx_ibo: GLuint,
    pub(super) pos_count: u32,
    pub(super) uv_count: u32,
    pub(super) idx_count: u32,
}

pub(super) struct GlOffscreen {
    pub(super) fbo: GLuint,
    pub(super) color_tex: GLuint,
    pub(super) ds_rbo: GLuint,
    pub(super) width: u32,
    pub(super) height: u32,
    pub(super) has_stencil: bool,
}

/// Native OpenGL render target (`OpenGlBackend::Target`).
pub struct OpenGlTarget {
    pub(super) capacity_width: u32,
    pub(super) capacity_height: u32,
    pub(super) effective_samples: u32,
    pub(super) effective_scale: u32,
    /// Resolved single-sampled `GL_RGBA8` color texture returned via `TargetInfo::native_texture`.
    pub(super) resolve_tex: GLuint,
    pub(super) resolve_fbo: GLuint,
    /// Multisampled color renderbuffer + FBO when `effective_samples > 1`.
    pub(super) msaa_color_rbo: GLuint,
    pub(super) msaa_fbo: GLuint,
    /// 2x supersampled single-sampled color texture + FBO when `effective_scale == 2`.
    pub(super) ssaa_color_tex: GLuint,
    pub(super) ssaa_fbo: GLuint,
    /// Depth24/Stencil8 renderbuffer attached to whichever FBO is the active Root draw target.
    pub(super) ds_rbo: GLuint,
    pub(super) _not_send_sync: PhantomData<*mut ()>,
}

impl OpenGlTarget {
    pub(super) fn empty() -> Self {
        Self {
            capacity_width: 0,
            capacity_height: 0,
            effective_samples: 1,
            effective_scale: 1,
            resolve_tex: 0,
            resolve_fbo: 0,
            msaa_color_rbo: 0,
            msaa_fbo: 0,
            ssaa_color_tex: 0,
            ssaa_fbo: 0,
            ds_rbo: 0,
            _not_send_sync: PhantomData,
        }
    }
    pub(crate) fn resolve_fbo_id(&self) -> u32 {
        self.resolve_fbo
    }
}


// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

#[inline]
pub(super) fn bgra_to_rgba_into<'a>(bgra: &[u8], scratch: &'a mut Vec<u8>) -> &'a [u8] {
    let n = bgra.len() & !3;
    scratch.resize(n, 0);
    for (src, dst) in bgra[..n].chunks_exact(4).zip(scratch[..n].chunks_exact_mut(4)) {
        dst[0] = src[2];
        dst[1] = src[1];
        dst[2] = src[0];
        dst[3] = src[3];
    }
    &scratch[..n]
}

unsafe fn compile_shader(
    gl: &GlFns,
    shader_type: GLenum,
    header: &str,
    body: &str,
) -> Result<GLuint, String> {
    let sh = (gl.glCreateShader)(shader_type);
    if sh == 0 {
        return Err("glCreateShader returned 0".to_string());
    }
    let ptrs = [
        header.as_ptr() as *const c_char,
        body.as_ptr() as *const c_char,
    ];
    let lens = [header.len() as GLint, body.len() as GLint];
    (gl.glShaderSource)(sh, 2, ptrs.as_ptr(), lens.as_ptr());
    (gl.glCompileShader)(sh);
    let mut ok: GLint = 0;
    (gl.glGetShaderiv)(sh, GL_COMPILE_STATUS, &mut ok);
    if ok == 0 {
        let mut log_len: GLint = 0;
        (gl.glGetShaderiv)(sh, GL_INFO_LOG_LENGTH, &mut log_len);
        let mut buf = vec![0u8; (log_len.max(1)) as usize];
        let mut written: GLsizei = 0;
        (gl.glGetShaderInfoLog)(
            sh,
            buf.len() as GLsizei,
            &mut written,
            buf.as_mut_ptr() as *mut c_char,
        );
        (gl.glDeleteShader)(sh);
        let msg = String::from_utf8_lossy(&buf[..(written.max(0) as usize)]).into_owned();
        return Err(format!("OpenGL shader compile error: {msg}"));
    }
    Ok(sh)
}

pub(super) unsafe fn link_program(
    gl: &GlFns,
    header: &str,
    vs_body: &str,
    fs_body: &str,
) -> Result<GLuint, String> {
    let vs = compile_shader(gl, GL_VERTEX_SHADER, header, vs_body)?;
    let fs = match compile_shader(gl, GL_FRAGMENT_SHADER, header, fs_body) {
        Ok(f) => f,
        Err(e) => {
            (gl.glDeleteShader)(vs);
            return Err(e);
        }
    };
    let prog = (gl.glCreateProgram)();
    if prog == 0 {
        (gl.glDeleteShader)(vs);
        (gl.glDeleteShader)(fs);
        return Err("glCreateProgram returned 0".to_string());
    }
    (gl.glAttachShader)(prog, vs);
    (gl.glAttachShader)(prog, fs);
    (gl.glLinkProgram)(prog);
    (gl.glDeleteShader)(vs);
    (gl.glDeleteShader)(fs);

    let mut ok: GLint = 0;
    (gl.glGetProgramiv)(prog, GL_LINK_STATUS, &mut ok);
    if ok == 0 {
        let mut log_len: GLint = 0;
        (gl.glGetProgramiv)(prog, GL_INFO_LOG_LENGTH, &mut log_len);
        let mut buf = vec![0u8; (log_len.max(1)) as usize];
        let mut written: GLsizei = 0;
        (gl.glGetProgramInfoLog)(
            prog,
            buf.len() as GLsizei,
            &mut written,
            buf.as_mut_ptr() as *mut c_char,
        );
        (gl.glDeleteProgram)(prog);
        let msg = String::from_utf8_lossy(&buf[..(written.max(0) as usize)]).into_owned();
        return Err(format!("OpenGL program link error: {msg}"));
    }
    Ok(prog)
}

pub(super) unsafe fn create_sampler(
    gl: &GlFns,
    min_filter: GLenum,
    mag_filter: GLenum,
    aniso: f32,
) -> GLuint {
    let mut s: GLuint = 0;
    (gl.glGenSamplers)(1, &mut s);
    (gl.glSamplerParameteri)(s, GL_TEXTURE_MIN_FILTER, min_filter as GLint);
    (gl.glSamplerParameteri)(s, GL_TEXTURE_MAG_FILTER, mag_filter as GLint);
    (gl.glSamplerParameteri)(s, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE as GLint);
    (gl.glSamplerParameteri)(s, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE as GLint);
    if aniso > 1.0 {
        (gl.glSamplerParameterf)(s, GL_TEXTURE_MAX_ANISOTROPY_EXT, aniso);
    }
    s
}

pub(super) unsafe fn create_rgba8_texture(gl: &GlFns, width: u32, height: u32) -> GLuint {
    let mut tex: GLuint = 0;
    (gl.glGenTextures)(1, &mut tex);
    if tex == 0 {
        return 0;
    }
    (gl.glBindTexture)(GL_TEXTURE_2D, tex);
    (gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR as GLint);
    (gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR as GLint);
    (gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE as GLint);
    (gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE as GLint);
    (gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_BASE_LEVEL, 0);
    (gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 0);
    (gl.glTexImage2D)(
        GL_TEXTURE_2D,
        0,
        GL_RGBA8 as GLint,
        width as GLsizei,
        height as GLsizei,
        0,
        GL_RGBA,
        GL_UNSIGNED_BYTE,
        ptr::null(),
    );
    tex
}
