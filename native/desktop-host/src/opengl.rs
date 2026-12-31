//! Cross-platform OpenGL 3.3 Core zero-copy GPU editor overlay renderer.
//!
//! Dynamically resolves GL 3.3 Core entry points from the currently bound context without ever
//! loading libraries from CWD, preserves all host GL state across every call, and supports both
//! 1x single-sampled FBOs (which already have a stencil attachment) and MSAA / 2x SSAA resolve
//! FBOs (which only have `GL_COLOR_ATTACHMENT0` and get paired with an internal overlay FBO +
//! cached `GL_DEPTH24_STENCIL8` renderbuffer without mutating the caller's FBO).

use crate::overlay::{lower_overlay_commands, OverlayOp, OverlayScratch};
use std::collections::HashMap;
use std::ffi::{c_char, c_void, CStr};
use std::marker::PhantomData;
use std::mem::transmute;
use std::ptr;

type GlGetProcAddress =
    unsafe extern "C" fn(symbol: *const c_char, user: *mut c_void) -> *const c_void;

type GLenum = u32;
type GLboolean = u8;
type GLbitfield = u32;
type GLint = i32;
type GLuint = u32;
type GLsizei = i32;
type GLfloat = f32;
type GLsizeiptr = isize;

const GL_NONE: GLenum = 0;
const GL_NO_ERROR: GLenum = 0;
const GL_ZERO: GLenum = 0;
const GL_ONE: GLenum = 1;
const GL_TRIANGLES: GLenum = 0x0004;
const GL_TRIANGLE_STRIP: GLenum = 0x0005;

const GL_EQUAL: GLenum = 0x0202;
const GL_NOTEQUAL: GLenum = 0x0205;
const GL_ALWAYS: GLenum = 0x0207;

const GL_ONE_MINUS_SRC_ALPHA: GLenum = 0x0303;

const GL_FRONT: GLenum = 0x0404;
const GL_BACK: GLenum = 0x0405;
const GL_FRONT_AND_BACK: GLenum = 0x0408;

const GL_POLYGON_MODE: GLenum = 0x0B40;
const GL_CULL_FACE: GLenum = 0x0B44;
const GL_DEPTH_TEST: GLenum = 0x0B71;
const GL_DEPTH_WRITEMASK: GLenum = 0x0B72;
const GL_STENCIL_TEST: GLenum = 0x0B90;
const GL_STENCIL_CLEAR_VALUE: GLenum = 0x0B91;
const GL_STENCIL_FUNC: GLenum = 0x0B92;
const GL_STENCIL_VALUE_MASK: GLenum = 0x0B93;
const GL_STENCIL_FAIL: GLenum = 0x0B94;
const GL_STENCIL_PASS_DEPTH_FAIL: GLenum = 0x0B95;
const GL_STENCIL_PASS_DEPTH_PASS: GLenum = 0x0B96;
const GL_STENCIL_REF: GLenum = 0x0B97;
const GL_STENCIL_WRITEMASK: GLenum = 0x0B98;
const GL_VIEWPORT: GLenum = 0x0BA2;
const GL_BLEND: GLenum = 0x0BE2;
const GL_COLOR_LOGIC_OP: GLenum = 0x0BF2;
const GL_SCISSOR_BOX: GLenum = 0x0C10;
const GL_SCISSOR_TEST: GLenum = 0x0C11;
const GL_COLOR_WRITEMASK: GLenum = 0x0C23;

const GL_TEXTURE_2D: GLenum = 0x0DE1;
const GL_UNSIGNED_INT: GLenum = 0x1405;
const GL_FLOAT: GLenum = 0x1406;

const GL_INVERT: GLenum = 0x150A;
const GL_TEXTURE: GLenum = 0x1702;
const GL_FILL: GLenum = 0x1B02;
const GL_KEEP: GLenum = 0x1E00;
const GL_INCR: GLenum = 0x1E02;
const GL_VERSION: GLenum = 0x1F02;

const GL_STENCIL_BUFFER_BIT: GLbitfield = 0x0000_0400;

const GL_FUNC_ADD: GLenum = 0x8006;
const GL_BLEND_EQUATION_RGB: GLenum = 0x8009;
const GL_MULTISAMPLE: GLenum = 0x809D;
const GL_SAMPLE_ALPHA_TO_COVERAGE: GLenum = 0x809E;
const GL_SAMPLE_COVERAGE: GLenum = 0x80A0;
const GL_BLEND_DST_RGB: GLenum = 0x80C8;
const GL_BLEND_SRC_RGB: GLenum = 0x80C9;
const GL_BLEND_DST_ALPHA: GLenum = 0x80CA;
const GL_BLEND_SRC_ALPHA: GLenum = 0x80CB;
const GL_DEPTH_STENCIL_ATTACHMENT: GLenum = 0x821A;
const GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE: GLenum = 0x8CD0;
const GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME: GLenum = 0x8CD1;
const GL_VERTEX_ARRAY_BINDING: GLenum = 0x85B5;
const GL_STENCIL_BACK_FUNC: GLenum = 0x8800;
const GL_STENCIL_BACK_FAIL: GLenum = 0x8801;
const GL_STENCIL_BACK_PASS_DEPTH_FAIL: GLenum = 0x8802;
const GL_STENCIL_BACK_PASS_DEPTH_PASS: GLenum = 0x8803;
const GL_BLEND_EQUATION_ALPHA: GLenum = 0x883D;
const GL_ARRAY_BUFFER: GLenum = 0x8892;
const GL_ELEMENT_ARRAY_BUFFER: GLenum = 0x8893;
const GL_ARRAY_BUFFER_BINDING: GLenum = 0x8894;
const GL_STREAM_DRAW: GLenum = 0x88E0;
const GL_DEPTH24_STENCIL8: GLenum = 0x88F0;
const GL_FRAGMENT_SHADER: GLenum = 0x8B30;
const GL_VERTEX_SHADER: GLenum = 0x8B31;
const GL_COMPILE_STATUS: GLenum = 0x8B81;
const GL_LINK_STATUS: GLenum = 0x8B82;
const GL_INFO_LOG_LENGTH: GLenum = 0x8B84;
const GL_CURRENT_PROGRAM: GLenum = 0x8B8D;
const GL_STENCIL_BACK_REF: GLenum = 0x8CA3;
const GL_STENCIL_BACK_VALUE_MASK: GLenum = 0x8CA4;
const GL_STENCIL_BACK_WRITEMASK: GLenum = 0x8CA5;
const GL_DRAW_FRAMEBUFFER_BINDING: GLenum = 0x8CA6;
const GL_RENDERBUFFER_BINDING: GLenum = 0x8CA7;
const GL_READ_FRAMEBUFFER: GLenum = 0x8CA8;
const GL_DRAW_FRAMEBUFFER: GLenum = 0x8CA9;
const GL_READ_FRAMEBUFFER_BINDING: GLenum = 0x8CAA;
const GL_RASTERIZER_DISCARD: GLenum = 0x8C89;
const GL_FRAMEBUFFER_COMPLETE: GLenum = 0x8CD5;
const GL_COLOR_ATTACHMENT0: GLenum = 0x8CE0;
const GL_STENCIL_ATTACHMENT: GLenum = 0x8D20;
const GL_RENDERBUFFER: GLenum = 0x8D41;
const GL_FRAMEBUFFER_SRGB: GLenum = 0x8DB9;
const GL_SAMPLE_MASK: GLenum = 0x8E51;
const GL_PRIMITIVE_RESTART: GLenum = 0x8F9D;

#[derive(Clone, Copy)]
#[allow(non_snake_case)]
struct GlFns {
    glGetError: unsafe extern "system" fn() -> GLenum,
    glGetString: unsafe extern "system" fn(name: GLenum) -> *const u8,
    glGetIntegerv: unsafe extern "system" fn(pname: GLenum, data: *mut GLint),
    glGetBooleanv: unsafe extern "system" fn(pname: GLenum, data: *mut GLboolean),
    glIsEnabled: unsafe extern "system" fn(cap: GLenum) -> GLboolean,

    glEnable: unsafe extern "system" fn(cap: GLenum),
    glDisable: unsafe extern "system" fn(cap: GLenum),
    glViewport: unsafe extern "system" fn(x: GLint, y: GLint, width: GLsizei, height: GLsizei),
    glScissor: unsafe extern "system" fn(x: GLint, y: GLint, width: GLsizei, height: GLsizei),
    glBlendFuncSeparate: unsafe extern "system" fn(
        sfactorRGB: GLenum,
        dfactorRGB: GLenum,
        sfactorAlpha: GLenum,
        dfactorAlpha: GLenum,
    ),
    glBlendEquationSeparate: unsafe extern "system" fn(modeRGB: GLenum, modeAlpha: GLenum),
    glColorMask: unsafe extern "system" fn(r: GLboolean, g: GLboolean, b: GLboolean, a: GLboolean),
    glDepthMask: unsafe extern "system" fn(flag: GLboolean),
    glPolygonMode: Option<unsafe extern "system" fn(face: GLenum, mode: GLenum)>,
    glStencilFunc: unsafe extern "system" fn(func: GLenum, r: GLint, mask: GLuint),
    glStencilFuncSeparate:
        unsafe extern "system" fn(face: GLenum, func: GLenum, r: GLint, mask: GLuint),
    glStencilOp: unsafe extern "system" fn(fail: GLenum, zfail: GLenum, zpass: GLenum),
    glStencilOpSeparate:
        unsafe extern "system" fn(face: GLenum, fail: GLenum, zfail: GLenum, zpass: GLenum),
    glStencilMask: unsafe extern "system" fn(mask: GLuint),
    glStencilMaskSeparate: unsafe extern "system" fn(face: GLenum, mask: GLuint),
    glClearStencil: unsafe extern "system" fn(s: GLint),
    glClear: unsafe extern "system" fn(mask: GLbitfield),

    glCreateShader: unsafe extern "system" fn(shader_type: GLenum) -> GLuint,
    glShaderSource: unsafe extern "system" fn(
        shader: GLuint,
        count: GLsizei,
        string: *const *const c_char,
        length: *const GLint,
    ),
    glCompileShader: unsafe extern "system" fn(shader: GLuint),
    glGetShaderiv: unsafe extern "system" fn(shader: GLuint, pname: GLenum, params: *mut GLint),
    glGetShaderInfoLog: unsafe extern "system" fn(
        shader: GLuint,
        buf_size: GLsizei,
        length: *mut GLsizei,
        info_log: *mut c_char,
    ),
    glDeleteShader: unsafe extern "system" fn(shader: GLuint),

    glCreateProgram: unsafe extern "system" fn() -> GLuint,
    glAttachShader: unsafe extern "system" fn(program: GLuint, shader: GLuint),
    glLinkProgram: unsafe extern "system" fn(program: GLuint),
    glGetProgramiv: unsafe extern "system" fn(program: GLuint, pname: GLenum, params: *mut GLint),
    glGetProgramInfoLog: unsafe extern "system" fn(
        program: GLuint,
        buf_size: GLsizei,
        length: *mut GLsizei,
        info_log: *mut c_char,
    ),
    glDeleteProgram: unsafe extern "system" fn(program: GLuint),
    glUseProgram: unsafe extern "system" fn(program: GLuint),
    glGetUniformLocation:
        unsafe extern "system" fn(program: GLuint, name: *const c_char) -> GLint,
    glUniform1f: unsafe extern "system" fn(loc: GLint, v0: GLfloat),
    glUniform2f: unsafe extern "system" fn(loc: GLint, v0: GLfloat, v1: GLfloat),
    glUniform4f:
        unsafe extern "system" fn(loc: GLint, v0: GLfloat, v1: GLfloat, v2: GLfloat, v3: GLfloat),

    glGenVertexArrays: unsafe extern "system" fn(n: GLsizei, arrays: *mut GLuint),
    glDeleteVertexArrays: unsafe extern "system" fn(n: GLsizei, arrays: *const GLuint),
    glBindVertexArray: unsafe extern "system" fn(array: GLuint),
    glGenBuffers: unsafe extern "system" fn(n: GLsizei, buffers: *mut GLuint),
    glDeleteBuffers: unsafe extern "system" fn(n: GLsizei, buffers: *const GLuint),
    glBindBuffer: unsafe extern "system" fn(target: GLenum, buffer: GLuint),
    glBufferData: unsafe extern "system" fn(
        target: GLenum,
        size: GLsizeiptr,
        data: *const c_void,
        usage: GLenum,
    ),
    glEnableVertexAttribArray: unsafe extern "system" fn(index: GLuint),
    glVertexAttribPointer: unsafe extern "system" fn(
        index: GLuint,
        size: GLint,
        ty: GLenum,
        normalized: GLboolean,
        stride: GLsizei,
        pointer: *const c_void,
    ),
    glVertexAttribDivisor: unsafe extern "system" fn(index: GLuint, divisor: GLuint),

    glDrawArraysInstanced: unsafe extern "system" fn(
        mode: GLenum,
        first: GLint,
        count: GLsizei,
        instancecount: GLsizei,
    ),
    glDrawElements: unsafe extern "system" fn(
        mode: GLenum,
        count: GLsizei,
        ty: GLenum,
        indices: *const c_void,
    ),

    glGenFramebuffers: unsafe extern "system" fn(n: GLsizei, framebuffers: *mut GLuint),
    glDeleteFramebuffers: unsafe extern "system" fn(n: GLsizei, framebuffers: *const GLuint),
    glBindFramebuffer: unsafe extern "system" fn(target: GLenum, framebuffer: GLuint),
    glFramebufferTexture2D: unsafe extern "system" fn(
        target: GLenum,
        attachment: GLenum,
        textarget: GLenum,
        texture: GLuint,
        level: GLint,
    ),
    glFramebufferRenderbuffer: unsafe extern "system" fn(
        target: GLenum,
        attachment: GLenum,
        renderbuffertarget: GLenum,
        renderbuffer: GLuint,
    ),
    glGetFramebufferAttachmentParameteriv: unsafe extern "system" fn(
        target: GLenum,
        attachment: GLenum,
        pname: GLenum,
        params: *mut GLint,
    ),
    glCheckFramebufferStatus: unsafe extern "system" fn(target: GLenum) -> GLenum,

    glGenRenderbuffers: unsafe extern "system" fn(n: GLsizei, renderbuffers: *mut GLuint),
    glDeleteRenderbuffers: unsafe extern "system" fn(n: GLsizei, renderbuffers: *const GLuint),
    glBindRenderbuffer: unsafe extern "system" fn(target: GLenum, renderbuffer: GLuint),
    glRenderbufferStorage: unsafe extern "system" fn(
        target: GLenum,
        internalformat: GLenum,
        width: GLsizei,
        height: GLsizei,
    ),
}

impl GlFns {
    unsafe fn load(loader: GlGetProcAddress, user: *mut c_void) -> Result<Self, String> {
        unsafe fn load_sym(
            loader: GlGetProcAddress,
            user: *mut c_void,
            sym: &CStr,
        ) -> Result<*const c_void, String> {
            let p = loader(sym.as_ptr(), user);
            let addr = p as usize;
            if addr == 0 || addr == 1 || addr == 2 || addr == 3 || addr == usize::MAX {
                Err(format!(
                    "OpenGL symbol not available: {}",
                    sym.to_string_lossy()
                ))
            } else {
                Ok(p)
            }
        }
        macro_rules! sym {
            ($name:literal) => {
                transmute(load_sym(loader, user, $name)?)
            };
        }
        Ok(Self {
            glGetError: sym!(c"glGetError"),
            glGetString: sym!(c"glGetString"),
            glGetIntegerv: sym!(c"glGetIntegerv"),
            glGetBooleanv: sym!(c"glGetBooleanv"),
            glIsEnabled: sym!(c"glIsEnabled"),

            glEnable: sym!(c"glEnable"),
            glDisable: sym!(c"glDisable"),
            glViewport: sym!(c"glViewport"),
            glScissor: sym!(c"glScissor"),
            glBlendFuncSeparate: sym!(c"glBlendFuncSeparate"),
            glBlendEquationSeparate: sym!(c"glBlendEquationSeparate"),
            glColorMask: sym!(c"glColorMask"),
            glDepthMask: sym!(c"glDepthMask"),
            glPolygonMode: load_sym(loader, user, c"glPolygonMode")
                .ok()
                .map(|p| transmute(p)),
            glStencilFunc: sym!(c"glStencilFunc"),
            glStencilFuncSeparate: sym!(c"glStencilFuncSeparate"),
            glStencilOp: sym!(c"glStencilOp"),
            glStencilOpSeparate: sym!(c"glStencilOpSeparate"),
            glStencilMask: sym!(c"glStencilMask"),
            glStencilMaskSeparate: sym!(c"glStencilMaskSeparate"),
            glClearStencil: sym!(c"glClearStencil"),
            glClear: sym!(c"glClear"),

            glCreateShader: sym!(c"glCreateShader"),
            glShaderSource: sym!(c"glShaderSource"),
            glCompileShader: sym!(c"glCompileShader"),
            glGetShaderiv: sym!(c"glGetShaderiv"),
            glGetShaderInfoLog: sym!(c"glGetShaderInfoLog"),
            glDeleteShader: sym!(c"glDeleteShader"),

            glCreateProgram: sym!(c"glCreateProgram"),
            glAttachShader: sym!(c"glAttachShader"),
            glLinkProgram: sym!(c"glLinkProgram"),
            glGetProgramiv: sym!(c"glGetProgramiv"),
            glGetProgramInfoLog: sym!(c"glGetProgramInfoLog"),
            glDeleteProgram: sym!(c"glDeleteProgram"),
            glUseProgram: sym!(c"glUseProgram"),
            glGetUniformLocation: sym!(c"glGetUniformLocation"),
            glUniform1f: sym!(c"glUniform1f"),
            glUniform2f: sym!(c"glUniform2f"),
            glUniform4f: sym!(c"glUniform4f"),

            glGenVertexArrays: sym!(c"glGenVertexArrays"),
            glDeleteVertexArrays: sym!(c"glDeleteVertexArrays"),
            glBindVertexArray: sym!(c"glBindVertexArray"),
            glGenBuffers: sym!(c"glGenBuffers"),
            glDeleteBuffers: sym!(c"glDeleteBuffers"),
            glBindBuffer: sym!(c"glBindBuffer"),
            glBufferData: sym!(c"glBufferData"),
            glEnableVertexAttribArray: sym!(c"glEnableVertexAttribArray"),
            glVertexAttribPointer: sym!(c"glVertexAttribPointer"),
            glVertexAttribDivisor: sym!(c"glVertexAttribDivisor"),

            glDrawArraysInstanced: sym!(c"glDrawArraysInstanced"),
            glDrawElements: sym!(c"glDrawElements"),

            glGenFramebuffers: sym!(c"glGenFramebuffers"),
            glDeleteFramebuffers: sym!(c"glDeleteFramebuffers"),
            glBindFramebuffer: sym!(c"glBindFramebuffer"),
            glFramebufferTexture2D: sym!(c"glFramebufferTexture2D"),
            glFramebufferRenderbuffer: sym!(c"glFramebufferRenderbuffer"),
            glGetFramebufferAttachmentParameteriv: sym!(c"glGetFramebufferAttachmentParameteriv"),
            glCheckFramebufferStatus: sym!(c"glCheckFramebufferStatus"),

            glGenRenderbuffers: sym!(c"glGenRenderbuffers"),
            glDeleteRenderbuffers: sym!(c"glDeleteRenderbuffers"),
            glBindRenderbuffer: sym!(c"glBindRenderbuffer"),
            glRenderbufferStorage: sym!(c"glRenderbufferStorage"),
        })
    }

    #[inline]
    unsafe fn get_int(&self, pname: GLenum) -> GLint {
        let mut v: GLint = 0;
        (self.glGetIntegerv)(pname, &mut v);
        v
    }

    #[inline]
    unsafe fn get_bool(&self, pname: GLenum) -> bool {
        let mut v: GLboolean = 0;
        (self.glGetBooleanv)(pname, &mut v);
        v != 0
    }

    #[inline]
    unsafe fn drain_errors(&self) {
        while (self.glGetError)() != GL_NO_ERROR {}
    }
}

// GLSL 330 core shaders matching `runtime/src/gpu/opengl.rs` (no Y-flip: canvas y=0 -> FBO row 0).
const SOLID_VS: &str = r#"#version 330 core
layout(location = 0) in vec2 a_pos;
uniform vec4 u_transform;
uniform vec2 u_target_size;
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
}
"#;

const SOLID_FS: &str = r#"#version 330 core
uniform vec4 u_solid_rgba;
layout(location = 0) out vec4 o_color;
void main() {
    o_color = u_solid_rgba;
}
"#;

const LINE_VS: &str = r#"#version 330 core
layout(location = 0) in vec4 a_seg;
uniform vec4 u_transform;
uniform vec2 u_target_size;
uniform float u_width_px;
out float v_across;
void main() {
    int vid = gl_VertexID;
    vec2 corner = vec2(float(vid & 1), (vid >= 2) ? 1.0 : -1.0);
    vec2 pa = vec2(u_transform.x * a_seg.x + u_transform.y, u_transform.z * a_seg.y + u_transform.w);
    vec2 pb = vec2(u_transform.x * a_seg.z + u_transform.y, u_transform.z * a_seg.w + u_transform.w);
    vec2 along = pb - pa;
    float span = max(length(along), 1e-4);
    vec2 dir = along / span;
    vec2 normal = vec2(-dir.y, dir.x);
    float reach = u_width_px * 0.5 + 1.0;
    vec2 p = mix(pa, pb, corner.x) + normal * (corner.y * reach) + dir * ((corner.x * 2.0 - 1.0) * 0.5);
    v_across = corner.y * reach;
    gl_Position = vec4(p.x / u_target_size.x * 2.0 - 1.0, p.y / u_target_size.y * 2.0 - 1.0, 0.0, 1.0);
}
"#;

const LINE_FS: &str = r#"#version 330 core
in float v_across;
uniform float u_width_px;
uniform float u_once_flag;
uniform vec4 u_color_premul;
layout(location = 0) out vec4 o_color;
void main() {
    float cov = clamp(u_width_px * 0.5 + 0.5 - abs(v_across), 0.0, 1.0);
    if (cov <= 0.0 || (u_once_flag > 0.0 && cov < 0.5)) discard;
    o_color = u_color_premul * cov;
}
"#;

const POINT_VS: &str = r#"#version 330 core
layout(location = 0) in vec2 a_center;
uniform vec4 u_transform;
uniform vec2 u_target_size;
uniform float u_radius_px;
out vec2 v_offset;
void main() {
    int vid = gl_VertexID;
    vec2 corner = vec2(float(vid & 1), float((vid >> 1) & 1));
    vec2 pc = vec2(u_transform.x * a_center.x + u_transform.y, u_transform.z * a_center.y + u_transform.w);
    float extent = u_radius_px + 1.0;
    vec2 off = (corner * 2.0 - 1.0) * extent;
    vec2 p = pc + off;
    v_offset = off;
    gl_Position = vec4(p.x / u_target_size.x * 2.0 - 1.0, p.y / u_target_size.y * 2.0 - 1.0, 0.0, 1.0);
}
"#;

const POINT_FS: &str = r#"#version 330 core
in vec2 v_offset;
uniform float u_radius_px;
uniform float u_ring_px;
uniform float u_once_flag;
uniform vec4 u_fill_premul;
uniform vec4 u_stroke_premul;
layout(location = 0) out vec4 o_color;
void main() {
    float d = length(v_offset);
    float outside = clamp(d - u_radius_px + 0.5, 0.0, 1.0);
    float inside = (u_ring_px > 0.0) ? clamp(d - (u_radius_px - u_ring_px) + 0.5, 0.0, 1.0) : 0.0;
    vec4 col = mix(u_fill_premul, u_stroke_premul, inside);
    float cov = 1.0 - outside;
    if (cov <= 0.0 || (u_once_flag > 0.0 && cov < 0.5)) discard;
    o_color = col * cov;
}
"#;

struct FullStateGuard {
    gl: GlFns,
    draw_fbo: GLint,
    read_fbo: GLint,
    renderbuffer: GLint,
    vao: GLint,
    array_buf: GLint,
    program: GLint,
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
}

impl FullStateGuard {
    unsafe fn save(gl: GlFns) -> Self {
        let draw_fbo = gl.get_int(GL_DRAW_FRAMEBUFFER_BINDING);
        let read_fbo = gl.get_int(GL_READ_FRAMEBUFFER_BINDING);
        let renderbuffer = gl.get_int(GL_RENDERBUFFER_BINDING);
        let vao = gl.get_int(GL_VERTEX_ARRAY_BINDING);
        let array_buf = gl.get_int(GL_ARRAY_BUFFER_BINDING);
        let program = gl.get_int(GL_CURRENT_PROGRAM);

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
        let clear_stencil = gl.get_int(GL_STENCIL_CLEAR_VALUE);

        let rasterizer_discard = (gl.glIsEnabled)(GL_RASTERIZER_DISCARD) != 0;
        if rasterizer_discard {
            (gl.glDisable)(GL_RASTERIZER_DISCARD);
        }
        let multisample = (gl.glIsEnabled)(GL_MULTISAMPLE) != 0;
        let sample_alpha_to_coverage = (gl.glIsEnabled)(GL_SAMPLE_ALPHA_TO_COVERAGE) != 0;
        if sample_alpha_to_coverage {
            (gl.glDisable)(GL_SAMPLE_ALPHA_TO_COVERAGE);
        }
        let sample_coverage = (gl.glIsEnabled)(GL_SAMPLE_COVERAGE) != 0;
        if sample_coverage {
            (gl.glDisable)(GL_SAMPLE_COVERAGE);
        }
        let sample_mask = (gl.glIsEnabled)(GL_SAMPLE_MASK) != 0;
        if sample_mask {
            (gl.glDisable)(GL_SAMPLE_MASK);
        }
        let framebuffer_srgb = (gl.glIsEnabled)(GL_FRAMEBUFFER_SRGB) != 0;
        if framebuffer_srgb {
            (gl.glDisable)(GL_FRAMEBUFFER_SRGB);
        }
        let color_logic_op = (gl.glIsEnabled)(GL_COLOR_LOGIC_OP) != 0;
        if color_logic_op {
            (gl.glDisable)(GL_COLOR_LOGIC_OP);
        }
        let mut polygon_mode = [GL_FILL as GLint; 2];
        if let Some(gl_polygon_mode) = gl.glPolygonMode {
            (gl.glGetIntegerv)(GL_POLYGON_MODE, polygon_mode.as_mut_ptr());
            if polygon_mode[0] != GL_FILL as GLint || polygon_mode[1] != GL_FILL as GLint {
                gl_polygon_mode(GL_FRONT_AND_BACK, GL_FILL);
            }
        }
        let primitive_restart = (gl.glIsEnabled)(GL_PRIMITIVE_RESTART) != 0;
        if primitive_restart {
            (gl.glDisable)(GL_PRIMITIVE_RESTART);
        }

        Self {
            gl,
            draw_fbo,
            read_fbo,
            renderbuffer,
            vao,
            array_buf,
            program,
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
        }
    }
}

impl Drop for FullStateGuard {
    fn drop(&mut self) {
        unsafe {
            let gl = &self.gl;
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
                if self.polygon_mode[0] != GL_FILL as GLint
                    || self.polygon_mode[1] != GL_FILL as GLint
                {
                    gl_polygon_mode(GL_FRONT_AND_BACK, self.polygon_mode[0] as GLenum);
                }
            }
            if self.primitive_restart {
                (gl.glEnable)(GL_PRIMITIVE_RESTART);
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
            (gl.glUseProgram)(self.program as GLuint);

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
            (gl.glClearStencil)(self.clear_stencil);
        }
    }
}

struct SolidProgram {
    prog: GLuint,
    u_transform: GLint,
    u_target_size: GLint,
    u_solid_rgba: GLint,
}

struct LineProgram {
    prog: GLuint,
    u_transform: GLint,
    u_target_size: GLint,
    u_width_px: GLint,
    u_once_flag: GLint,
    u_color_premul: GLint,
}

struct PointProgram {
    prog: GLuint,
    u_transform: GLint,
    u_target_size: GLint,
    u_radius_px: GLint,
    u_ring_px: GLint,
    u_once_flag: GLint,
    u_fill_premul: GLint,
    u_stroke_premul: GLint,
}

unsafe fn compile_shader(gl: &GlFns, shader_type: GLenum, src: &str) -> Result<GLuint, String> {
    let sh = (gl.glCreateShader)(shader_type);
    if sh == 0 {
        return Err("glCreateShader returned 0".to_string());
    }
    let ptr = src.as_ptr() as *const c_char;
    let len = src.len() as GLint;
    (gl.glShaderSource)(sh, 1, &ptr, &len);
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
        return Err(format!("OpenGL overlay shader compile error: {msg}"));
    }
    Ok(sh)
}

unsafe fn link_program(gl: &GlFns, vs_src: &str, fs_src: &str) -> Result<GLuint, String> {
    let vs = compile_shader(gl, GL_VERTEX_SHADER, vs_src)?;
    let fs = match compile_shader(gl, GL_FRAGMENT_SHADER, fs_src) {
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
        return Err(format!("OpenGL overlay program link error: {msg}"));
    }
    Ok(prog)
}

const MAX_CACHED_STENCILS: usize = 8;

pub struct OpenGlOverlay {
    gl: GlFns,
    prog_solid: SolidProgram,
    prog_line: LineProgram,
    prog_point: PointProgram,
    vao_solid: GLuint,
    solid_pos_vbo: GLuint,
    solid_idx_ibo: GLuint,
    vao_line: GLuint,
    line_vbo: GLuint,
    vao_point: GLuint,
    point_vbo: GLuint,
    overlay_fbo: GLuint,
    stencil_cache: HashMap<(u32, u32), (GLuint, u64)>,
    stencil_lru_seq: u64,
    scratch: OverlayScratch,
    ops: Vec<OverlayOp>,
    _not_send_sync: PhantomData<*mut ()>,
}

impl Drop for OpenGlOverlay {
    fn drop(&mut self) {
        unsafe {
            let gl = &self.gl;
            if (gl.glGetString)(GL_VERSION).is_null() {
                return;
            }
            for (_, (rbo, _)) in self.stencil_cache.drain() {
                if rbo != 0 {
                    (gl.glDeleteRenderbuffers)(1, &rbo);
                }
            }
            if self.overlay_fbo != 0 {
                (gl.glDeleteFramebuffers)(1, &self.overlay_fbo);
            }
            let vaos = [self.vao_solid, self.vao_line, self.vao_point];
            (gl.glDeleteVertexArrays)(vaos.len() as GLsizei, vaos.as_ptr());
            let bufs = [
                self.solid_pos_vbo,
                self.solid_idx_ibo,
                self.line_vbo,
                self.point_vbo,
            ];
            (gl.glDeleteBuffers)(bufs.len() as GLsizei, bufs.as_ptr());
            (gl.glDeleteProgram)(self.prog_solid.prog);
            (gl.glDeleteProgram)(self.prog_line.prog);
            (gl.glDeleteProgram)(self.prog_point.prog);
        }
    }
}

impl OpenGlOverlay {
    pub fn new_current() -> Result<Self, String> {
        #[cfg(target_os = "windows")]
        {
            type HMODULE = *mut c_void;
            type WglGetProcAddressFn = unsafe extern "system" fn(*const c_char) -> *const c_void;
            #[link(name = "kernel32")]
            extern "system" {
                fn GetModuleHandleA(module_name: *const c_char) -> HMODULE;
                fn GetProcAddress(module: HMODULE, proc_name: *const c_char) -> *mut c_void;
            }
            struct WinLoader {
                opengl32: HMODULE,
                get_proc: Option<WglGetProcAddressFn>,
            }
            unsafe extern "C" fn win_loader(
                sym: *const c_char,
                user: *mut c_void,
            ) -> *const c_void {
                let ctx = &*(user as *const WinLoader);
                if let Some(gp) = ctx.get_proc {
                    let p = gp(sym);
                    let addr = p as usize;
                    if addr != 0 && addr != 1 && addr != 2 && addr != 3 && addr != usize::MAX {
                        return p;
                    }
                }
                if !ctx.opengl32.is_null() {
                    let p = GetProcAddress(ctx.opengl32, sym);
                    if !p.is_null() {
                        return p as *const c_void;
                    }
                }
                ptr::null()
            }
            unsafe {
                let opengl32 = GetModuleHandleA(c"opengl32.dll".as_ptr());
                if opengl32.is_null() {
                    return Err("opengl32.dll is not loaded in the current process".to_string());
                }
                let wgl_raw = GetProcAddress(opengl32, c"wglGetProcAddress".as_ptr());
                let get_proc = (!wgl_raw.is_null())
                    .then(|| transmute::<*mut c_void, WglGetProcAddressFn>(wgl_raw));
                let mut state = WinLoader { opengl32, get_proc };
                Self::new_with_loader(win_loader, (&mut state as *mut WinLoader).cast())
            }
        }
        #[cfg(target_os = "macos")]
        {
            const RTLD_LAZY: i32 = 1;
            const RTLD_NOLOAD: i32 = 16;
            extern "C" {
                fn dlopen(filename: *const c_char, flags: i32) -> *mut c_void;
                fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
                fn dlclose(handle: *mut c_void) -> i32;
            }
            unsafe extern "C" fn macos_loader(
                sym: *const c_char,
                user: *mut c_void,
            ) -> *const c_void {
                if !user.is_null() {
                    let p = dlsym(user, sym);
                    if !p.is_null() {
                        return p as *const c_void;
                    }
                }
                dlsym((-2isize) as *mut c_void, sym) as *const c_void
            }
            unsafe {
                let h = dlopen(
                    c"/System/Library/Frameworks/OpenGL.framework/OpenGL".as_ptr(),
                    RTLD_LAZY | RTLD_NOLOAD,
                );
                let res = Self::new_with_loader(macos_loader, h);
                if !h.is_null() {
                    dlclose(h);
                }
                res
            }
        }
        #[cfg(all(unix, not(any(target_os = "macos", target_os = "ios"))))]
        {
            type GlxOrEglGetProcFn = unsafe extern "C" fn(*const c_char) -> *const c_void;
            type CurrentCtxFn = unsafe extern "C" fn() -> *mut c_void;
            const RTLD_LAZY: i32 = 1;
            #[cfg(all(
                any(target_os = "linux", target_os = "android", target_env = "ohos"),
                not(target_env = "musl")
            ))]
            const RTLD_NOLOAD: i32 = 4;
            #[cfg(not(all(
                any(target_os = "linux", target_os = "android", target_env = "ohos"),
                not(target_env = "musl")
            )))]
            const RTLD_NOLOAD: i32 = 0;
            const RTLD_DEFAULT: *mut c_void = ptr::null_mut();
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
                fn dlclose(handle: *mut c_void) -> i32;
            }
            struct UnixLoader {
                get_proc: Option<GlxOrEglGetProcFn>,
                core_handle: *mut c_void,
                loader_handle: *mut c_void,
            }
            unsafe extern "C" fn unix_loader(
                sym: *const c_char,
                user: *mut c_void,
            ) -> *const c_void {
                let ctx = &*(user as *const UnixLoader);
                if let Some(gp) = ctx.get_proc {
                    let p = gp(sym);
                    if !p.is_null() {
                        return p;
                    }
                }
                if !ctx.core_handle.is_null() {
                    let p = dlsym(ctx.core_handle, sym);
                    if !p.is_null() {
                        return p as *const c_void;
                    }
                }
                if !ctx.loader_handle.is_null() {
                    let p = dlsym(ctx.loader_handle, sym);
                    if !p.is_null() {
                        return p as *const c_void;
                    }
                }
                dlsym(RTLD_DEFAULT, sym) as *const c_void
            }
            unsafe {
                let mut loader_handle: *mut c_void = ptr::null_mut();
                let mut core_handle: *mut c_void = ptr::null_mut();

                let mut egl_cur = dlsym(RTLD_DEFAULT, c"eglGetCurrentContext".as_ptr());
                let mut has_egl = !egl_cur.is_null()
                    && !transmute::<*mut c_void, CurrentCtxFn>(egl_cur)().is_null();
                if !has_egl && egl_cur.is_null() && RTLD_NOLOAD != 0 {
                    for lib in &[c"libEGL.so.1", c"libEGL.so"] {
                        let h = dlopen(lib.as_ptr(), RTLD_LAZY | RTLD_NOLOAD);
                        if !h.is_null() {
                            egl_cur = dlsym(h, c"eglGetCurrentContext".as_ptr());
                            if !egl_cur.is_null() {
                                has_egl = !transmute::<*mut c_void, CurrentCtxFn>(egl_cur)()
                                    .is_null();
                            }
                            dlclose(h);
                            if !egl_cur.is_null() {
                                break;
                            }
                        }
                    }
                }
                let glx_cur = dlsym(RTLD_DEFAULT, c"glXGetCurrentContext".as_ptr());
                let has_glx = !glx_cur.is_null()
                    && !transmute::<*mut c_void, CurrentCtxFn>(glx_cur)().is_null();
                let prefer_egl = has_egl && !has_glx;

                let resolve_in = |handle: *mut c_void| -> Option<GlxOrEglGetProcFn> {
                    let names: &[&CStr] = if prefer_egl {
                        &[
                            c"eglGetProcAddress",
                            c"glXGetProcAddressARB",
                            c"glXGetProcAddress",
                        ]
                    } else {
                        &[
                            c"glXGetProcAddressARB",
                            c"glXGetProcAddress",
                            c"eglGetProcAddress",
                        ]
                    };
                    for name in names {
                        let p = dlsym(handle, name.as_ptr());
                        if !p.is_null() {
                            return Some(transmute::<*mut c_void, GlxOrEglGetProcFn>(p));
                        }
                    }
                    None
                };

                let mut get_proc = resolve_in(RTLD_DEFAULT);
                if get_proc.is_none() && RTLD_NOLOAD != 0 {
                    let candidates: &[&CStr] = if prefer_egl {
                        &[c"libEGL.so.1", c"libEGL.so", c"libGL.so.1"]
                    } else {
                        &[c"libGL.so.1", c"libGLX.so.0", c"libEGL.so.1", c"libEGL.so"]
                    };
                    for lib in candidates {
                        let h = dlopen(lib.as_ptr(), RTLD_LAZY | RTLD_NOLOAD);
                        if !h.is_null() {
                            if let Some(gp) = resolve_in(h) {
                                get_proc = Some(gp);
                                loader_handle = h;
                                break;
                            }
                            dlclose(h);
                        }
                    }
                }
                if RTLD_NOLOAD != 0 {
                    for lib in &[c"libOpenGL.so.0", c"libGL.so.1", c"libGL.so"] {
                        let h = dlopen(lib.as_ptr(), RTLD_LAZY | RTLD_NOLOAD);
                        if !h.is_null() {
                            core_handle = h;
                            break;
                        }
                    }
                }
                let mut state = UnixLoader {
                    get_proc,
                    core_handle,
                    loader_handle,
                };
                let res = Self::new_with_loader(unix_loader, (&mut state as *mut UnixLoader).cast());
                if !core_handle.is_null() {
                    dlclose(core_handle);
                }
                if !loader_handle.is_null() {
                    dlclose(loader_handle);
                }
                res
            }
        }
        #[cfg(not(any(
            target_os = "windows",
            target_os = "macos",
            all(unix, not(any(target_os = "macos", target_os = "ios")))
        )))]
        {
            Err("OpenGL current-context loader is not supported on this target".to_string())
        }
    }

    unsafe fn new_with_loader(loader: GlGetProcAddress, user: *mut c_void) -> Result<Self, String> {
        let gl = GlFns::load(loader, user)?;
        if (gl.glGetString)(GL_VERSION).is_null() {
            return Err(
                "OpenGL context is not current (glGetString(GL_VERSION) returned null)".to_string(),
            );
        }
        gl.drain_errors();

        let _guard = FullStateGuard::save(gl);

        let p_solid = link_program(&gl, SOLID_VS, SOLID_FS)?;
        let p_line = match link_program(&gl, LINE_VS, LINE_FS) {
            Ok(p) => p,
            Err(e) => {
                (gl.glDeleteProgram)(p_solid);
                return Err(e);
            }
        };
        let p_point = match link_program(&gl, POINT_VS, POINT_FS) {
            Ok(p) => p,
            Err(e) => {
                (gl.glDeleteProgram)(p_solid);
                (gl.glDeleteProgram)(p_line);
                return Err(e);
            }
        };

        let prog_solid = SolidProgram {
            prog: p_solid,
            u_transform: (gl.glGetUniformLocation)(p_solid, c"u_transform".as_ptr()),
            u_target_size: (gl.glGetUniformLocation)(p_solid, c"u_target_size".as_ptr()),
            u_solid_rgba: (gl.glGetUniformLocation)(p_solid, c"u_solid_rgba".as_ptr()),
        };
        let prog_line = LineProgram {
            prog: p_line,
            u_transform: (gl.glGetUniformLocation)(p_line, c"u_transform".as_ptr()),
            u_target_size: (gl.glGetUniformLocation)(p_line, c"u_target_size".as_ptr()),
            u_width_px: (gl.glGetUniformLocation)(p_line, c"u_width_px".as_ptr()),
            u_once_flag: (gl.glGetUniformLocation)(p_line, c"u_once_flag".as_ptr()),
            u_color_premul: (gl.glGetUniformLocation)(p_line, c"u_color_premul".as_ptr()),
        };
        let prog_point = PointProgram {
            prog: p_point,
            u_transform: (gl.glGetUniformLocation)(p_point, c"u_transform".as_ptr()),
            u_target_size: (gl.glGetUniformLocation)(p_point, c"u_target_size".as_ptr()),
            u_radius_px: (gl.glGetUniformLocation)(p_point, c"u_radius_px".as_ptr()),
            u_ring_px: (gl.glGetUniformLocation)(p_point, c"u_ring_px".as_ptr()),
            u_once_flag: (gl.glGetUniformLocation)(p_point, c"u_once_flag".as_ptr()),
            u_fill_premul: (gl.glGetUniformLocation)(p_point, c"u_fill_premul".as_ptr()),
            u_stroke_premul: (gl.glGetUniformLocation)(p_point, c"u_stroke_premul".as_ptr()),
        };

        let mut vaos = [0u32; 3];
        (gl.glGenVertexArrays)(3, vaos.as_mut_ptr());
        let [vao_solid, vao_line, vao_point] = vaos;

        let mut bufs = [0u32; 4];
        (gl.glGenBuffers)(4, bufs.as_mut_ptr());
        let [solid_pos_vbo, solid_idx_ibo, line_vbo, point_vbo] = bufs;

        (gl.glBindVertexArray)(vao_solid);
        (gl.glBindBuffer)(GL_ARRAY_BUFFER, solid_pos_vbo);
        (gl.glEnableVertexAttribArray)(0);
        (gl.glVertexAttribPointer)(0, 2, GL_FLOAT, 0, 8, ptr::null());
        (gl.glBindBuffer)(GL_ELEMENT_ARRAY_BUFFER, solid_idx_ibo);

        (gl.glBindVertexArray)(vao_line);
        (gl.glBindBuffer)(GL_ARRAY_BUFFER, line_vbo);
        (gl.glEnableVertexAttribArray)(0);
        (gl.glVertexAttribPointer)(0, 4, GL_FLOAT, 0, 16, ptr::null());
        (gl.glVertexAttribDivisor)(0, 1);

        (gl.glBindVertexArray)(vao_point);
        (gl.glBindBuffer)(GL_ARRAY_BUFFER, point_vbo);
        (gl.glEnableVertexAttribArray)(0);
        (gl.glVertexAttribPointer)(0, 2, GL_FLOAT, 0, 8, ptr::null());
        (gl.glVertexAttribDivisor)(0, 1);

        let mut overlay_fbo: GLuint = 0;
        (gl.glGenFramebuffers)(1, &mut overlay_fbo);

        drop(_guard);
        Ok(Self {
            gl,
            prog_solid,
            prog_line,
            prog_point,
            vao_solid,
            solid_pos_vbo,
            solid_idx_ibo,
            vao_line,
            line_vbo,
            vao_point,
            point_vbo,
            overlay_fbo,
            stencil_cache: HashMap::new(),
            stencil_lru_seq: 0,
            scratch: OverlayScratch::default(),
            ops: Vec::new(),
            _not_send_sync: PhantomData,
        })
    }

    unsafe fn ensure_stencil_rbo(&mut self, w: u32, h: u32) -> Option<GLuint> {
        self.stencil_lru_seq = self.stencil_lru_seq.wrapping_add(1);
        let seq = self.stencil_lru_seq;
        if let Some((rbo, last_used)) = self.stencil_cache.get_mut(&(w, h)) {
            *last_used = seq;
            return Some(*rbo);
        }

        if self.stencil_cache.len() >= MAX_CACHED_STENCILS {
            if let Some((&evict_key, _)) =
                self.stencil_cache.iter().min_by_key(|(_, (_, s))| *s)
            {
                if let Some((old_rbo, _)) = self.stencil_cache.remove(&evict_key) {
                    (self.gl.glDeleteRenderbuffers)(1, &old_rbo);
                }
            }
        }

        let mut rbo: GLuint = 0;
        (self.gl.glGenRenderbuffers)(1, &mut rbo);
        if rbo == 0 {
            return None;
        }
        (self.gl.glBindRenderbuffer)(GL_RENDERBUFFER, rbo);
        (self.gl.glRenderbufferStorage)(
            GL_RENDERBUFFER,
            GL_DEPTH24_STENCIL8,
            w as GLsizei,
            h as GLsizei,
        );
        (self.gl.glBindRenderbuffer)(GL_RENDERBUFFER, 0);
        if (self.gl.glGetError)() != GL_NO_ERROR {
            (self.gl.glDeleteRenderbuffers)(1, &rbo);
            return None;
        }
        self.stencil_cache.insert((w, h), (rbo, seq));
        Some(rbo)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn draw(
        &mut self,
        native_target_handle: u64,
        target_capacity_w: u32,
        target_capacity_h: u32,
        _native_format: i32,
        logical_w: u32,
        logical_h: u32,
        transform: [f32; 4],
        commands: &[u32],
    ) -> bool {
        let Ok(fbo_id) = u32::try_from(native_target_handle) else {
            return false;
        };
        if fbo_id == 0
            || target_capacity_w == 0
            || target_capacity_h == 0
            || logical_w == 0
            || logical_h == 0
            || logical_w > target_capacity_w
            || logical_h > target_capacity_h
        {
            return false;
        }
        if !lower_overlay_commands(commands, &mut self.scratch, &mut self.ops) {
            return false;
        }
        if self.ops.is_empty() {
            return true;
        }

        unsafe {
            if (self.gl.glGetString)(GL_VERSION).is_null() {
                return false;
            }
            let _guard = FullStateGuard::save(self.gl);
            self.gl.drain_errors();

            // Check whether the caller's FBO (`resolve_fbo`) already has a stencil attachment
            // (1x single-sampled) or lacks one (MSAA / 2x SSAA resolve FBO).
            (self.gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, fbo_id);
            let mut st_type: GLint = GL_NONE as GLint;
            (self.gl.glGetFramebufferAttachmentParameteriv)(
                GL_DRAW_FRAMEBUFFER,
                GL_STENCIL_ATTACHMENT,
                GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE,
                &mut st_type,
            );
            let _ = (self.gl.glGetError)();

            let mut used_internal_fbo = false;
            let mut attached_color_type: GLenum = GL_NONE;

            if st_type == GL_NONE as GLint {
                let mut col_type: GLint = GL_NONE as GLint;
                let mut col_name: GLint = 0;
                (self.gl.glGetFramebufferAttachmentParameteriv)(
                    GL_DRAW_FRAMEBUFFER,
                    GL_COLOR_ATTACHMENT0,
                    GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE,
                    &mut col_type,
                );
                (self.gl.glGetFramebufferAttachmentParameteriv)(
                    GL_DRAW_FRAMEBUFFER,
                    GL_COLOR_ATTACHMENT0,
                    GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME,
                    &mut col_name,
                );
                self.gl.drain_errors();

                if col_name <= 0
                    || (col_type as GLenum != GL_TEXTURE && col_type as GLenum != GL_RENDERBUFFER)
                    || self.overlay_fbo == 0
                {
                    return false;
                }
                let Some(ds_rbo) = self.ensure_stencil_rbo(target_capacity_w, target_capacity_h)
                else {
                    return false;
                };
                (self.gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, self.overlay_fbo);
                if col_type as GLenum == GL_TEXTURE {
                    (self.gl.glFramebufferTexture2D)(
                        GL_DRAW_FRAMEBUFFER,
                        GL_COLOR_ATTACHMENT0,
                        GL_TEXTURE_2D,
                        col_name as GLuint,
                        0,
                    );
                } else {
                    (self.gl.glFramebufferRenderbuffer)(
                        GL_DRAW_FRAMEBUFFER,
                        GL_COLOR_ATTACHMENT0,
                        GL_RENDERBUFFER,
                        col_name as GLuint,
                    );
                }
                (self.gl.glFramebufferRenderbuffer)(
                    GL_DRAW_FRAMEBUFFER,
                    GL_DEPTH_STENCIL_ATTACHMENT,
                    GL_RENDERBUFFER,
                    ds_rbo,
                );
                if (self.gl.glCheckFramebufferStatus)(GL_DRAW_FRAMEBUFFER)
                    != GL_FRAMEBUFFER_COMPLETE
                {
                    if col_type as GLenum == GL_TEXTURE {
                        (self.gl.glFramebufferTexture2D)(
                            GL_DRAW_FRAMEBUFFER,
                            GL_COLOR_ATTACHMENT0,
                            GL_TEXTURE_2D,
                            0,
                            0,
                        );
                    } else {
                        (self.gl.glFramebufferRenderbuffer)(
                            GL_DRAW_FRAMEBUFFER,
                            GL_COLOR_ATTACHMENT0,
                            GL_RENDERBUFFER,
                            0,
                        );
                    }
                    return false;
                }
                used_internal_fbo = true;
                attached_color_type = col_type as GLenum;
            }

            let gl = &self.gl;
            (gl.glDisable)(GL_MULTISAMPLE);
            (gl.glDisable)(GL_DEPTH_TEST);
            (gl.glDepthMask)(0);
            (gl.glDisable)(GL_CULL_FACE);
            (gl.glViewport)(0, 0, logical_w as GLsizei, logical_h as GLsizei);

            // Clear stencil ONLY (NEVER color - LoadOp = Load!).
            (gl.glDisable)(GL_SCISSOR_TEST);
            (gl.glStencilMask)(0xFF);
            (gl.glClearStencil)(0);
            (gl.glClear)(GL_STENCIL_BUFFER_BIT);

            (gl.glEnable)(GL_SCISSOR_TEST);
            (gl.glScissor)(0, 0, logical_w as GLsizei, logical_h as GLsizei);

            (gl.glEnable)(GL_BLEND);
            (gl.glBlendEquationSeparate)(GL_FUNC_ADD, GL_FUNC_ADD);
            (gl.glBlendFuncSeparate)(
                GL_ONE,
                GL_ONE_MINUS_SRC_ALPHA,
                GL_ONE,
                GL_ONE_MINUS_SRC_ALPHA,
            );

            for &op in &self.ops {
                match op {
                    OverlayOp::ClearStencil => {
                        (gl.glDisable)(GL_SCISSOR_TEST);
                        (gl.glStencilMask)(0xFF);
                        (gl.glClearStencil)(0);
                        (gl.glClear)(GL_STENCIL_BUFFER_BIT);
                        (gl.glEnable)(GL_SCISSOR_TEST);
                        (gl.glScissor)(0, 0, logical_w as GLsizei, logical_h as GLsizei);
                    }
                    OverlayOp::DrawLines {
                        seg_offset,
                        seg_count,
                        width_px,
                        color_premul,
                        once_stencil,
                    } => {
                        if seg_count == 0 {
                            continue;
                        }
                        let seg_slice = &self.scratch.floats[seg_offset..seg_offset + seg_count * 4];
                        (gl.glBindVertexArray)(self.vao_line);
                        (gl.glBindBuffer)(GL_ARRAY_BUFFER, self.line_vbo);
                        (gl.glBufferData)(
                            GL_ARRAY_BUFFER,
                            std::mem::size_of_val(seg_slice) as GLsizeiptr,
                            seg_slice.as_ptr() as *const c_void,
                            GL_STREAM_DRAW,
                        );
                        (gl.glColorMask)(1, 1, 1, 1);
                        if once_stencil {
                            (gl.glEnable)(GL_STENCIL_TEST);
                            (gl.glStencilFunc)(GL_EQUAL, 0, 0xFF);
                            (gl.glStencilMask)(0xFF);
                            (gl.glStencilOp)(GL_KEEP, GL_KEEP, GL_INCR);
                        } else {
                            (gl.glDisable)(GL_STENCIL_TEST);
                        }
                        let pl = &self.prog_line;
                        (gl.glUseProgram)(pl.prog);
                        (gl.glUniform4f)(
                            pl.u_transform,
                            transform[0],
                            transform[1],
                            transform[2],
                            transform[3],
                        );
                        (gl.glUniform2f)(pl.u_target_size, logical_w as f32, logical_h as f32);
                        (gl.glUniform1f)(pl.u_width_px, width_px);
                        (gl.glUniform1f)(pl.u_once_flag, if once_stencil { 1.0 } else { 0.0 });
                        (gl.glUniform4f)(
                            pl.u_color_premul,
                            color_premul[0],
                            color_premul[1],
                            color_premul[2],
                            color_premul[3],
                        );
                        (gl.glDrawArraysInstanced)(GL_TRIANGLE_STRIP, 0, 4, seg_count as GLsizei);
                    }
                    OverlayOp::DrawPoints {
                        pt_offset,
                        pt_count,
                        radius_px,
                        ring_px,
                        fill_premul,
                        stroke_premul,
                        once_stencil,
                    } => {
                        if pt_count == 0 {
                            continue;
                        }
                        let pt_slice = &self.scratch.floats[pt_offset..pt_offset + pt_count * 2];
                        (gl.glBindVertexArray)(self.vao_point);
                        (gl.glBindBuffer)(GL_ARRAY_BUFFER, self.point_vbo);
                        (gl.glBufferData)(
                            GL_ARRAY_BUFFER,
                            std::mem::size_of_val(pt_slice) as GLsizeiptr,
                            pt_slice.as_ptr() as *const c_void,
                            GL_STREAM_DRAW,
                        );
                        (gl.glColorMask)(1, 1, 1, 1);
                        if once_stencil {
                            (gl.glEnable)(GL_STENCIL_TEST);
                            (gl.glStencilFunc)(GL_EQUAL, 0, 0xFF);
                            (gl.glStencilMask)(0xFF);
                            (gl.glStencilOp)(GL_KEEP, GL_KEEP, GL_INCR);
                        } else {
                            (gl.glDisable)(GL_STENCIL_TEST);
                        }
                        let pp = &self.prog_point;
                        (gl.glUseProgram)(pp.prog);
                        (gl.glUniform4f)(
                            pp.u_transform,
                            transform[0],
                            transform[1],
                            transform[2],
                            transform[3],
                        );
                        (gl.glUniform2f)(pp.u_target_size, logical_w as f32, logical_h as f32);
                        (gl.glUniform1f)(pp.u_radius_px, radius_px);
                        (gl.glUniform1f)(pp.u_ring_px, ring_px);
                        (gl.glUniform1f)(pp.u_once_flag, if once_stencil { 1.0 } else { 0.0 });
                        (gl.glUniform4f)(
                            pp.u_fill_premul,
                            fill_premul[0],
                            fill_premul[1],
                            fill_premul[2],
                            fill_premul[3],
                        );
                        (gl.glUniform4f)(
                            pp.u_stroke_premul,
                            stroke_premul[0],
                            stroke_premul[1],
                            stroke_premul[2],
                            stroke_premul[3],
                        );
                        (gl.glDrawArraysInstanced)(GL_TRIANGLE_STRIP, 0, 4, pt_count as GLsizei);
                    }
                    OverlayOp::FillInvertEvenOdd {
                        pos_offset,
                        pos_len,
                        idx_offset,
                        idx_len,
                    } => {
                        if pos_len == 0 || idx_len == 0 {
                            continue;
                        }
                        let pos_slice = &self.scratch.floats[pos_offset..pos_offset + pos_len];
                        let idx_slice = &self.scratch.indices[idx_offset..idx_offset + idx_len];
                        (gl.glBindVertexArray)(self.vao_solid);
                        (gl.glBindBuffer)(GL_ARRAY_BUFFER, self.solid_pos_vbo);
                        (gl.glBufferData)(
                            GL_ARRAY_BUFFER,
                            std::mem::size_of_val(pos_slice) as GLsizeiptr,
                            pos_slice.as_ptr() as *const c_void,
                            GL_STREAM_DRAW,
                        );
                        (gl.glBindBuffer)(GL_ELEMENT_ARRAY_BUFFER, self.solid_idx_ibo);
                        (gl.glBufferData)(
                            GL_ELEMENT_ARRAY_BUFFER,
                            std::mem::size_of_val(idx_slice) as GLsizeiptr,
                            idx_slice.as_ptr() as *const c_void,
                            GL_STREAM_DRAW,
                        );
                        (gl.glColorMask)(0, 0, 0, 0);
                        (gl.glEnable)(GL_STENCIL_TEST);
                        (gl.glStencilFunc)(GL_ALWAYS, 0, 0xFF);
                        (gl.glStencilMask)(0xFF);
                        (gl.glStencilOp)(GL_KEEP, GL_KEEP, GL_INVERT);
                        let ps = &self.prog_solid;
                        (gl.glUseProgram)(ps.prog);
                        (gl.glUniform4f)(
                            ps.u_transform,
                            transform[0],
                            transform[1],
                            transform[2],
                            transform[3],
                        );
                        (gl.glUniform2f)(ps.u_target_size, logical_w as f32, logical_h as f32);
                        (gl.glUniform4f)(ps.u_solid_rgba, 0.0, 0.0, 0.0, 0.0);
                        (gl.glDrawElements)(
                            GL_TRIANGLES,
                            idx_len as GLsizei,
                            GL_UNSIGNED_INT,
                            ptr::null(),
                        );
                    }
                    OverlayOp::FillCoverEvenOdd {
                        pos_offset,
                        pos_len,
                        idx_offset,
                        idx_len,
                        color_premul,
                    } => {
                        if pos_len == 0 || idx_len == 0 {
                            continue;
                        }
                        let pos_slice = &self.scratch.floats[pos_offset..pos_offset + pos_len];
                        let idx_slice = &self.scratch.indices[idx_offset..idx_offset + idx_len];
                        (gl.glBindVertexArray)(self.vao_solid);
                        (gl.glBindBuffer)(GL_ARRAY_BUFFER, self.solid_pos_vbo);
                        (gl.glBufferData)(
                            GL_ARRAY_BUFFER,
                            std::mem::size_of_val(pos_slice) as GLsizeiptr,
                            pos_slice.as_ptr() as *const c_void,
                            GL_STREAM_DRAW,
                        );
                        (gl.glBindBuffer)(GL_ELEMENT_ARRAY_BUFFER, self.solid_idx_ibo);
                        (gl.glBufferData)(
                            GL_ELEMENT_ARRAY_BUFFER,
                            std::mem::size_of_val(idx_slice) as GLsizeiptr,
                            idx_slice.as_ptr() as *const c_void,
                            GL_STREAM_DRAW,
                        );
                        (gl.glColorMask)(1, 1, 1, 1);
                        (gl.glEnable)(GL_STENCIL_TEST);
                        (gl.glStencilFunc)(GL_NOTEQUAL, 0, 0xFF);
                        (gl.glStencilMask)(0xFF);
                        (gl.glStencilOp)(GL_ZERO, GL_ZERO, GL_ZERO);
                        let ps = &self.prog_solid;
                        (gl.glUseProgram)(ps.prog);
                        (gl.glUniform4f)(
                            ps.u_transform,
                            transform[0],
                            transform[1],
                            transform[2],
                            transform[3],
                        );
                        (gl.glUniform2f)(ps.u_target_size, logical_w as f32, logical_h as f32);
                        (gl.glUniform4f)(
                            ps.u_solid_rgba,
                            color_premul[0],
                            color_premul[1],
                            color_premul[2],
                            color_premul[3],
                        );
                        (gl.glDrawElements)(
                            GL_TRIANGLES,
                            idx_len as GLsizei,
                            GL_UNSIGNED_INT,
                            ptr::null(),
                        );
                    }
                }
            }

            // Detach caller's color attachment from internal `overlay_fbo` so we never hold a dangling ref.
            if used_internal_fbo {
                if attached_color_type == GL_TEXTURE {
                    (gl.glFramebufferTexture2D)(
                        GL_DRAW_FRAMEBUFFER,
                        GL_COLOR_ATTACHMENT0,
                        GL_TEXTURE_2D,
                        0,
                        0,
                    );
                } else {
                    (gl.glFramebufferRenderbuffer)(
                        GL_DRAW_FRAMEBUFFER,
                        GL_COLOR_ATTACHMENT0,
                        GL_RENDERBUFFER,
                        0,
                    );
                }
            }
            true
        }
    }
}

#[cfg(all(test, target_os = "windows"))]
mod tests {
    use super::*;
    use crate::overlay::{CMD_FILL_BATCH, CMD_LINE_BATCH, CMD_POINT_BATCH, CMD_POLYLINE_BATCH};
    use crate::software::draw_overlay_software;

    type HWND = *mut c_void;
    type HDC = *mut c_void;
    type HGLRC = *mut c_void;
    type HMODULE = *mut c_void;
    type BOOL = i32;

    const GL_RGBA: GLenum = 0x1908;
    const GL_RGBA8: GLenum = 0x8058;
    const GL_UNSIGNED_BYTE: GLenum = 0x1401;
    const GL_COLOR_BUFFER_BIT: GLbitfield = 0x4000;
    const GL_TEXTURE_MIN_FILTER: GLenum = 0x2801;
    const GL_TEXTURE_MAG_FILTER: GLenum = 0x2800;
    const GL_NEAREST: GLenum = 0x2600;
    const GL_PACK_ALIGNMENT: GLenum = 0x0D05;

    #[allow(non_snake_case, non_camel_case_types)]
    #[repr(C)]
    struct PIXELFORMATDESCRIPTOR {
        nSize: u16,
        nVersion: u16,
        dwFlags: u32,
        iPixelType: u8,
        cColorBits: u8,
        cRedBits: u8,
        cRedShift: u8,
        cGreenBits: u8,
        cGreenShift: u8,
        cBlueBits: u8,
        cBlueShift: u8,
        cAlphaBits: u8,
        cAlphaShift: u8,
        cAccumBits: u8,
        cAccumRedBits: u8,
        cAccumGreenBits: u8,
        cAccumBlueBits: u8,
        cAccumAlphaBits: u8,
        cDepthBits: u8,
        cStencilBits: u8,
        cAuxBuffers: u8,
        iLayerType: u8,
        bReserved: u8,
        dwLayerMask: u32,
        dwVisibleMask: u32,
        dwDamageMask: u32,
    }

    #[allow(non_snake_case)]
    #[link(name = "user32", kind = "dylib")]
    extern "system" {
        fn CreateWindowExA(
            dwExStyle: u32,
            lpClassName: *const c_char,
            lpWindowName: *const c_char,
            dwStyle: u32,
            X: i32,
            Y: i32,
            nWidth: i32,
            nHeight: i32,
            hWndParent: HWND,
            hMenu: *mut c_void,
            hInstance: *mut c_void,
            lpParam: *mut c_void,
        ) -> HWND;
        fn DestroyWindow(hWnd: HWND) -> BOOL;
        fn GetDC(hWnd: HWND) -> HDC;
        fn ReleaseDC(hWnd: HWND, hDC: HDC) -> i32;
    }

    #[link(name = "gdi32", kind = "dylib")]
    extern "system" {
        fn ChoosePixelFormat(hdc: HDC, ppfd: *const PIXELFORMATDESCRIPTOR) -> i32;
        fn SetPixelFormat(hdc: HDC, format: i32, ppfd: *const PIXELFORMATDESCRIPTOR) -> BOOL;
    }

    #[allow(non_snake_case)]
    #[link(name = "opengl32", kind = "dylib")]
    extern "system" {
        fn wglCreateContext(hdc: HDC) -> HGLRC;
        fn wglDeleteContext(hglrc: HGLRC) -> BOOL;
        fn wglMakeCurrent(hdc: HDC, hglrc: HGLRC) -> BOOL;
        fn wglGetProcAddress(lpszProc: *const c_char) -> *const c_void;
    }

    #[allow(non_snake_case)]
    #[link(name = "kernel32", kind = "dylib")]
    extern "system" {
        fn GetModuleHandleA(lpModuleName: *const c_char) -> HMODULE;
        fn GetProcAddress(hModule: HMODULE, lpProcName: *const c_char) -> *mut c_void;
    }

    struct WglCore33Context {
        hwnd: HWND,
        hdc: HDC,
        hglrc: HGLRC,
        opengl32: HMODULE,
    }

    impl WglCore33Context {
        unsafe fn create() -> Option<Self> {
            let hwnd = CreateWindowExA(
                0,
                c"STATIC".as_ptr(),
                c"psd2live_dh_gl33_test".as_ptr(),
                0x8000_0000,
                0,
                0,
                64,
                64,
                ptr::null_mut(),
                ptr::null_mut(),
                ptr::null_mut(),
                ptr::null_mut(),
            );
            if hwnd.is_null() {
                return None;
            }
            let hdc = GetDC(hwnd);
            if hdc.is_null() {
                DestroyWindow(hwnd);
                return None;
            }
            let pfd = PIXELFORMATDESCRIPTOR {
                nSize: std::mem::size_of::<PIXELFORMATDESCRIPTOR>() as u16,
                nVersion: 1,
                dwFlags: 0x0004 | 0x0020 | 0x0001,
                iPixelType: 0,
                cColorBits: 32,
                cRedBits: 0,
                cRedShift: 0,
                cGreenBits: 0,
                cGreenShift: 0,
                cBlueBits: 0,
                cBlueShift: 0,
                cAlphaBits: 8,
                cAlphaShift: 0,
                cAccumBits: 0,
                cAccumRedBits: 0,
                cAccumGreenBits: 0,
                cAccumBlueBits: 0,
                cAccumAlphaBits: 0,
                cDepthBits: 24,
                cStencilBits: 8,
                cAuxBuffers: 0,
                iLayerType: 0,
                bReserved: 0,
                dwLayerMask: 0,
                dwVisibleMask: 0,
                dwDamageMask: 0,
            };
            let pf = ChoosePixelFormat(hdc, &pfd);
            if pf == 0 || SetPixelFormat(hdc, pf, &pfd) == 0 {
                ReleaseDC(hwnd, hdc);
                DestroyWindow(hwnd);
                return None;
            }
            let legacy = wglCreateContext(hdc);
            if legacy.is_null() || wglMakeCurrent(hdc, legacy) == 0 {
                if !legacy.is_null() {
                    wglDeleteContext(legacy);
                }
                ReleaseDC(hwnd, hdc);
                DestroyWindow(hwnd);
                return None;
            }
            let create_attribs_ptr = wglGetProcAddress(c"wglCreateContextAttribsARB".as_ptr());
            let addr = create_attribs_ptr as usize;
            if addr == 0 || addr == 1 || addr == 2 || addr == 3 || addr == usize::MAX {
                wglMakeCurrent(ptr::null_mut(), ptr::null_mut());
                wglDeleteContext(legacy);
                ReleaseDC(hwnd, hdc);
                DestroyWindow(hwnd);
                return None;
            }
            let create_attribs: unsafe extern "system" fn(HDC, HGLRC, *const i32) -> HGLRC =
                transmute(create_attribs_ptr);
            let attribs = [0x2091, 3, 0x2092, 3, 0x9126, 0x0001, 0];
            let core = create_attribs(hdc, ptr::null_mut(), attribs.as_ptr());
            wglMakeCurrent(ptr::null_mut(), ptr::null_mut());
            wglDeleteContext(legacy);
            if core.is_null() || wglMakeCurrent(hdc, core) == 0 {
                if !core.is_null() {
                    wglDeleteContext(core);
                }
                ReleaseDC(hwnd, hdc);
                DestroyWindow(hwnd);
                return None;
            }
            let opengl32 = GetModuleHandleA(c"opengl32.dll".as_ptr());
            Some(Self {
                hwnd,
                hdc,
                hglrc: core,
                opengl32,
            })
        }

        unsafe fn get_proc(&self, sym: &CStr) -> *const c_void {
            let p = wglGetProcAddress(sym.as_ptr());
            let addr = p as usize;
            if addr != 0 && addr != 1 && addr != 2 && addr != 3 && addr != usize::MAX {
                return p;
            }
            GetProcAddress(self.opengl32, sym.as_ptr()) as *const c_void
        }
    }

    impl Drop for WglCore33Context {
        fn drop(&mut self) {
            unsafe {
                wglMakeCurrent(ptr::null_mut(), ptr::null_mut());
                wglDeleteContext(self.hglrc);
                ReleaseDC(self.hwnd, self.hdc);
                DestroyWindow(self.hwnd);
            }
        }
    }

    #[test]
    fn opengl_overlay_load_preserves_artwork_with_and_without_fbo_stencil_and_matches_software() {
        unsafe {
            let Some(ctx) = WglCore33Context::create() else {
                return;
            };
            let mut ov = OpenGlOverlay::new_current()
                .expect("OpenGlOverlay::new_current must succeed on WGL Core 3.3 context");

            let gl_gen_textures: unsafe extern "system" fn(GLsizei, *mut GLuint) =
                transmute(ctx.get_proc(c"glGenTextures"));
            let gl_delete_textures: unsafe extern "system" fn(GLsizei, *const GLuint) =
                transmute(ctx.get_proc(c"glDeleteTextures"));
            let gl_bind_texture: unsafe extern "system" fn(GLenum, GLuint) =
                transmute(ctx.get_proc(c"glBindTexture"));
            let gl_tex_image_2d: unsafe extern "system" fn(
                GLenum,
                GLint,
                GLint,
                GLsizei,
                GLsizei,
                GLint,
                GLenum,
                GLenum,
                *const c_void,
            ) = transmute(ctx.get_proc(c"glTexImage2D"));
            let gl_tex_param_i: unsafe extern "system" fn(GLenum, GLenum, GLint) =
                transmute(ctx.get_proc(c"glTexParameteri"));
            let gl_clear_color: unsafe extern "system" fn(GLfloat, GLfloat, GLfloat, GLfloat) =
                transmute(ctx.get_proc(c"glClearColor"));
            let gl_read_pixels: unsafe extern "system" fn(
                GLint,
                GLint,
                GLsizei,
                GLsizei,
                GLenum,
                GLenum,
                *mut c_void,
            ) = transmute(ctx.get_proc(c"glReadPixels"));
            let gl_pixel_store_i: unsafe extern "system" fn(GLenum, GLint) =
                transmute(ctx.get_proc(c"glPixelStorei"));

            let cap_w = 128u32;
            let cap_h = 128u32;
            let log_w = 96u32;
            let log_h = 80u32;

            let mut cmds = Vec::new();
            // Even-odd FillBatch donut
            cmds.extend_from_slice(&[CMD_FILL_BATCH, 0x80FF_2020, 2, 4]);
            for &v in &[8.0f32, 8.0, 44.0, 8.0, 44.0, 44.0, 8.0, 44.0] {
                cmds.push(v.to_bits());
            }
            cmds.push(4);
            for &v in &[16.0f32, 16.0, 36.0, 16.0, 36.0, 36.0, 16.0, 36.0] {
                cmds.push(v.to_bits());
            }
            // Semi-transparent closed PolylineBatch (once_stencil)
            cmds.extend_from_slice(&[CMD_POLYLINE_BATCH, 0x8000_FF00, 4.0f32.to_bits(), 1, 4]);
            for &v in &[54.0f32, 10.0, 86.0, 10.0, 86.0, 42.0, 54.0, 42.0] {
                cmds.push(v.to_bits());
            }
            // LineBatch
            cmds.extend_from_slice(&[CMD_LINE_BATCH, 0xFFFF_FFFF, 2.0f32.to_bits(), 1]);
            for &v in &[10.0f32, 64.0, 86.0, 64.0] {
                cmds.push(v.to_bits());
            }
            // PointBatch
            cmds.extend_from_slice(&[
                CMD_POINT_BATCH,
                0xFF20_E040,
                0xFFFF_FF00,
                6.0f32.to_bits(),
                2.0f32.to_bits(),
                1,
            ]);
            for &v in &[70.0f32, 64.0] {
                cmds.push(v.to_bits());
            }

            let tr = [1.0f32, 0.0, 1.0, 0.0];
            let mut sw_px = vec![0u8; (log_w * log_h * 4) as usize];
            for px in sw_px.chunks_exact_mut(4) {
                px.copy_from_slice(&[51, 102, 153, 255]);
            }
            assert!(draw_overlay_software(&mut sw_px, log_w, log_h, tr, &cmds));

            // Test BOTH: (1) FBO with stencil (1x mode), and (2) color-only FBO without stencil (MSAA/SSAA resolve_fbo mode)!
            for with_stencil in [true, false] {
                let mut tex: GLuint = 0;
                gl_gen_textures(1, &mut tex);
                gl_bind_texture(GL_TEXTURE_2D, tex);
                gl_tex_param_i(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST as GLint);
                gl_tex_param_i(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST as GLint);
                gl_tex_image_2d(
                    GL_TEXTURE_2D,
                    0,
                    GL_RGBA8 as GLint,
                    cap_w as GLsizei,
                    cap_h as GLsizei,
                    0,
                    GL_RGBA,
                    GL_UNSIGNED_BYTE,
                    ptr::null(),
                );

                let mut fbo: GLuint = 0;
                (ov.gl.glGenFramebuffers)(1, &mut fbo);
                (ov.gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, fbo);
                (ov.gl.glFramebufferTexture2D)(
                    GL_DRAW_FRAMEBUFFER,
                    GL_COLOR_ATTACHMENT0,
                    GL_TEXTURE_2D,
                    tex,
                    0,
                );
                let mut ds_rbo: GLuint = 0;
                if with_stencil {
                    (ov.gl.glGenRenderbuffers)(1, &mut ds_rbo);
                    (ov.gl.glBindRenderbuffer)(GL_RENDERBUFFER, ds_rbo);
                    (ov.gl.glRenderbufferStorage)(
                        GL_RENDERBUFFER,
                        GL_DEPTH24_STENCIL8,
                        cap_w as GLsizei,
                        cap_h as GLsizei,
                    );
                    (ov.gl.glFramebufferRenderbuffer)(
                        GL_DRAW_FRAMEBUFFER,
                        GL_DEPTH_STENCIL_ATTACHMENT,
                        GL_RENDERBUFFER,
                        ds_rbo,
                    );
                }
                assert_eq!(
                    (ov.gl.glCheckFramebufferStatus)(GL_DRAW_FRAMEBUFFER),
                    GL_FRAMEBUFFER_COMPLETE
                );

                // Clear FBO to non-zero Artwork background (51, 102, 153, 255)
                (ov.gl.glDisable)(GL_SCISSOR_TEST);
                (ov.gl.glColorMask)(1, 1, 1, 1);
                gl_clear_color(51.0 / 255.0, 102.0 / 255.0, 153.0 / 255.0, 1.0);
                (ov.gl.glClear)(GL_COLOR_BUFFER_BIT);

                // Set sentinel host state to prove FullStateGuard restores everything
                (ov.gl.glEnable)(GL_FRAMEBUFFER_SRGB);
                (ov.gl.glViewport)(7, 11, 55, 44);
                (ov.gl.glEnable)(GL_SCISSOR_TEST);
                (ov.gl.glScissor)(3, 5, 22, 19);

                assert!(ov.draw(
                    fbo as u64,
                    cap_w,
                    cap_h,
                    GL_RGBA8 as i32,
                    log_w,
                    log_h,
                    tr,
                    &cmds,
                ));

                // Verify sentinel host GL state was restored verbatim
                assert_ne!((ov.gl.glIsEnabled)(GL_FRAMEBUFFER_SRGB), 0);
                let mut vp = [0i32; 4];
                (ov.gl.glGetIntegerv)(GL_VIEWPORT, vp.as_mut_ptr());
                assert_eq!(vp, [7, 11, 55, 44]);
                let mut sc = [0i32; 4];
                (ov.gl.glGetIntegerv)(GL_SCISSOR_BOX, sc.as_mut_ptr());
                assert_eq!(sc, [3, 5, 22, 19]);
                assert_eq!(ov.gl.get_int(GL_DRAW_FRAMEBUFFER_BINDING), fbo as GLint);
                (ov.gl.glDisable)(GL_FRAMEBUFFER_SRGB);

                // Readback top-left logical_w x logical_h
                let mut gl_px = vec![0u8; (log_w * log_h * 4) as usize];
                (ov.gl.glBindFramebuffer)(GL_READ_FRAMEBUFFER, fbo);
                gl_pixel_store_i(GL_PACK_ALIGNMENT, 1);
                gl_read_pixels(
                    0,
                    0,
                    log_w as GLsizei,
                    log_h as GLsizei,
                    GL_RGBA,
                    GL_UNSIGNED_BYTE,
                    gl_px.as_mut_ptr() as *mut c_void,
                );
                assert_eq!((ov.gl.glGetError)(), GL_NO_ERROR);

                // Untouched background and donut hole must preserve (51, 102, 153, 255)
                let bg_off = (2 * log_w as usize + 2) * 4;
                assert_eq!(&gl_px[bg_off..bg_off + 4], &[51, 102, 153, 255]);
                let hole_off = (26 * log_w as usize + 26) * 4;
                assert_eq!(&gl_px[hole_off..hole_off + 4], &[51, 102, 153, 255]);

                // Key pixels must match Software pixel-for-pixel (within 2 LSB for GPU rounding)
                for &(px, py) in &[
                    (12usize, 12usize),
                    (54, 10),
                    (70, 10),
                    (30, 64),
                    (70, 64),
                    (75, 64),
                ] {
                    let off = (py * log_w as usize + px) * 4;
                    for c in 0..4 {
                        let diff = (gl_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                        assert!(
                            diff <= 2,
                            "OpenGL (with_stencil={with_stencil}) vs Software mismatch at ({px},{py}) ch {c}: gl={:?} sw={:?}",
                            &gl_px[off..off + 4],
                            &sw_px[off..off + 4],
                        );
                    }
                }
                // Verify once_stencil prevented double-blending at corner (54, 10) vs edge (70, 10)
                let corner_off = (10 * log_w as usize + 54) * 4;
                let edge_off = (10 * log_w as usize + 70) * 4;
                for c in 0..4 {
                    assert!(
                        (gl_px[corner_off + c] as i32 - gl_px[edge_off + c] as i32).abs() <= 1,
                        "OpenGL (with_stencil={with_stencil}) once_stencil failed at corner"
                    );
                }

                (ov.gl.glBindFramebuffer)(GL_DRAW_FRAMEBUFFER, 0);
                (ov.gl.glBindFramebuffer)(GL_READ_FRAMEBUFFER, 0);
                (ov.gl.glDeleteFramebuffers)(1, &fbo);
                if ds_rbo != 0 {
                    (ov.gl.glDeleteRenderbuffers)(1, &ds_rbo);
                }
                gl_delete_textures(1, &tex);
            }
            drop(ov);
        }
    }

    #[test]
    fn opengl_overlay_c_abi_y_flip_and_midstream_clear_stencil_parity() {
        unsafe {
            let Some(ctx) = WglCore33Context::create() else {
                return;
            };
            let mut err = [0 as c_char; 256];
            let handle = crate::psd2live_overlay_create_opengl_current(err.as_mut_ptr(), err.len());
            assert!(!handle.is_null(), "C ABI create_opengl_current failed");

            let gl_gen_textures: unsafe extern "system" fn(GLsizei, *mut GLuint) =
                transmute(ctx.get_proc(c"glGenTextures"));
            let gl_delete_textures: unsafe extern "system" fn(GLsizei, *const GLuint) =
                transmute(ctx.get_proc(c"glDeleteTextures"));
            let gl_bind_texture: unsafe extern "system" fn(GLenum, GLuint) =
                transmute(ctx.get_proc(c"glBindTexture"));
            let gl_tex_image_2d: unsafe extern "system" fn(
                GLenum,
                GLint,
                GLint,
                GLsizei,
                GLsizei,
                GLint,
                GLenum,
                GLenum,
                *const c_void,
            ) = transmute(ctx.get_proc(c"glTexImage2D"));
            let gl_gen_fbos: unsafe extern "system" fn(GLsizei, *mut GLuint) =
                transmute(ctx.get_proc(c"glGenFramebuffers"));
            let gl_delete_fbos: unsafe extern "system" fn(GLsizei, *const GLuint) =
                transmute(ctx.get_proc(c"glDeleteFramebuffers"));
            let gl_bind_fbo: unsafe extern "system" fn(GLenum, GLuint) =
                transmute(ctx.get_proc(c"glBindFramebuffer"));
            let gl_fbo_tex2d: unsafe extern "system" fn(GLenum, GLenum, GLenum, GLuint, GLint) =
                transmute(ctx.get_proc(c"glFramebufferTexture2D"));
            let gl_clear_color: unsafe extern "system" fn(GLfloat, GLfloat, GLfloat, GLfloat) =
                transmute(ctx.get_proc(c"glClearColor"));
            let gl_clear: unsafe extern "system" fn(GLbitfield) =
                transmute(ctx.get_proc(c"glClear"));
            let gl_read_pixels: unsafe extern "system" fn(
                GLint,
                GLint,
                GLsizei,
                GLsizei,
                GLenum,
                GLenum,
                *mut c_void,
            ) = transmute(ctx.get_proc(c"glReadPixels"));
            let gl_pixel_store_i: unsafe extern "system" fn(GLenum, GLint) =
                transmute(ctx.get_proc(c"glPixelStorei"));

            let cap_w = 128u32;
            let cap_h = 64u32;
            let log_w = 80u32;
            let log_h = 60u32;

            let mut tex: GLuint = 0;
            gl_gen_textures(1, &mut tex);
            gl_bind_texture(GL_TEXTURE_2D, tex);
            gl_tex_image_2d(
                GL_TEXTURE_2D,
                0,
                GL_RGBA8 as GLint,
                cap_w as GLsizei,
                cap_h as GLsizei,
                0,
                GL_RGBA,
                GL_UNSIGNED_BYTE,
                ptr::null(),
            );
            let mut fbo: GLuint = 0;
            gl_gen_fbos(1, &mut fbo);
            gl_bind_fbo(GL_DRAW_FRAMEBUFFER, fbo);
            gl_fbo_tex2d(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
            gl_clear_color(30.0 / 255.0, 60.0 / 255.0, 90.0 / 255.0, 1.0);
            gl_clear(GL_COLOR_BUFFER_BIT);

            let tr = [2.0f32, 10.0, -2.0, 56.0];
            let mut cmds = Vec::new();
            cmds.extend_from_slice(&[CMD_POLYLINE_BATCH, 0x80FF_0000, 4.0f32.to_bits(), 0, 3]);
            for &v in &[2.0f32, 4.0, 14.0, 4.0, 14.0, 16.0] {
                cmds.push(v.to_bits());
            }
            cmds.extend_from_slice(&[CMD_FILL_BATCH, 0x8000_FF00, 2, 4]);
            for &v in &[18.0f32, 4.0, 32.0, 4.0, 32.0, 22.0, 18.0, 22.0] {
                cmds.push(v.to_bits());
            }
            cmds.push(4);
            for &v in &[22.0f32, 8.0, 28.0, 8.0, 28.0, 18.0, 22.0, 18.0] {
                cmds.push(v.to_bits());
            }
            cmds.extend_from_slice(&[CMD_POLYLINE_BATCH, 0x8000_00FF, 3.0f32.to_bits(), 1, 3]);
            for &v in &[2.0f32, 22.0, 12.0, 22.0, 7.0, 26.0] {
                cmds.push(v.to_bits());
            }

            assert!(crate::psd2live_overlay_draw(
                handle,
                fbo as u64,
                cap_w,
                cap_h,
                GL_RGBA8 as i32,
                log_w,
                log_h,
                tr.as_ptr(),
                cmds.as_ptr(),
                cmds.len(),
            ));

            let mut gl_rgba = vec![0u8; (log_w * log_h * 4) as usize];
            gl_bind_fbo(GL_READ_FRAMEBUFFER, fbo);
            gl_pixel_store_i(GL_PACK_ALIGNMENT, 1);
            gl_read_pixels(
                0,
                0,
                log_w as GLsizei,
                log_h as GLsizei,
                GL_RGBA,
                GL_UNSIGNED_BYTE,
                gl_rgba.as_mut_ptr() as *mut c_void,
            );

            let mut sw_rgba = vec![0u8; (log_w * log_h * 4) as usize];
            for px in sw_rgba.chunks_exact_mut(4) {
                px.copy_from_slice(&[30, 60, 90, 255]);
            }
            assert!(draw_overlay_software(&mut sw_rgba, log_w, log_h, tr, &cmds));

            for &(px, py) in &[(1usize, 1usize), (26, 48), (48, 44), (60, 30)] {
                let off = (py * log_w as usize + px) * 4;
                for c in 0..4 {
                    let diff = (gl_rgba[off + c] as i32 - sw_rgba[off + c] as i32).abs();
                    assert!(
                        diff <= 2,
                        "OpenGL y-flip mismatch at ({px},{py}) ch {c}: gl={:?} sw={:?}",
                        &gl_rgba[off..off + 4],
                        &sw_rgba[off..off + 4],
                    );
                }
            }

            crate::psd2live_overlay_destroy(handle);
            gl_bind_fbo(GL_DRAW_FRAMEBUFFER, 0);
            gl_bind_fbo(GL_READ_FRAMEBUFFER, 0);
            gl_delete_fbos(1, &fbo);
            gl_delete_textures(1, &tex);
        }
    }
}
