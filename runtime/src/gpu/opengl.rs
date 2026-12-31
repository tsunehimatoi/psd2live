//! Native cross-platform OpenGL 3.3 Core & OpenGL ES 3.0 `GpuBackend` (`P2L_GPU_BACKEND_OPENGL`).
//!
//! Zero external crate dependencies: dynamically resolves all GL 3.3 Core / GLES 3.0 entrypoints
//! through a caller-supplied `GlGetProcAddress` loader, supports both desktop OpenGL 3.3 Core
//! (Windows / Linux / macOS) and OpenGL ES 3.0 (Android / iOS / HarmonyOS NEXT / ANGLE),
//! preserves host OpenGL state across every entry point for safe context sharing (e.g. `egui_glow`,
//! Skia, SDL, GLFW, Qt, Unity), and matches `SoftwareBackend`, `D3d12Backend`, and `MetalBackend`
//! across every `LowOp`.

use super::{
    CullMode, FrameScratch, GpuBackend, HwBlend, LowOp, MaskSampling, MeshShaderMode, MipLevel,
    PassTarget, StencilMode, TargetInfo, TriSource, BACKEND_OPENGL, FILTER_ANISO_16X,
    FILTER_ANISO_4X, FILTER_ANISO_8X, FILTER_NEAREST, FILTER_TRILINEAR,
};
use std::collections::HashMap;
use std::ffi::{c_char, c_void, CStr, CString};
use std::marker::PhantomData;
use std::mem::transmute;
use std::ptr;

/// Host-provided OpenGL / OpenGL ES procedure loader callback (`wglGetProcAddress`,
/// `glXGetProcAddress`, `eglGetProcAddress`, `NSLookupAndBindSymbol`, `glutin::display::get_proc_address`, etc.).
pub type GlGetProcAddress =
    unsafe extern "C" fn(symbol: *const c_char, user: *mut c_void) -> *const c_void;

type GLenum = u32;
type GLboolean = u8;
type GLbitfield = u32;
type GLint = i32;
type GLuint = u32;
type GLsizei = i32;
type GLfloat = f32;
type GLsizeiptr = isize;

// Core OpenGL 3.3 / OpenGL ES 3.0 constants.
const GL_NO_ERROR: GLenum = 0;
const GL_ZERO: GLenum = 0;
const GL_ONE: GLenum = 1;
const GL_TRIANGLES: GLenum = 0x0004;
const GL_TRIANGLE_STRIP: GLenum = 0x0005;

const GL_EQUAL: GLenum = 0x0202;
const GL_NOTEQUAL: GLenum = 0x0205;
const GL_ALWAYS: GLenum = 0x0207;

const GL_ONE_MINUS_SRC_ALPHA: GLenum = 0x0303;
const GL_DST_COLOR: GLenum = 0x0306;

const GL_FRONT: GLenum = 0x0404;
const GL_BACK: GLenum = 0x0405;
const GL_FRONT_AND_BACK: GLenum = 0x0408;
const GL_CW: GLenum = 0x0900;

const GL_POLYGON_MODE: GLenum = 0x0B40;
const GL_CULL_FACE: GLenum = 0x0B44;
const GL_CULL_FACE_MODE: GLenum = 0x0B45;
const GL_FRONT_FACE: GLenum = 0x0B46;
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
const GL_COLOR_CLEAR_VALUE: GLenum = 0x0C22;
const GL_COLOR_WRITEMASK: GLenum = 0x0C23;

const GL_UNPACK_ROW_LENGTH: GLenum = 0x0CF2;
const GL_UNPACK_SKIP_ROWS: GLenum = 0x0CF3;
const GL_UNPACK_SKIP_PIXELS: GLenum = 0x0CF4;
const GL_UNPACK_ALIGNMENT: GLenum = 0x0CF5;
const GL_PACK_ROW_LENGTH: GLenum = 0x0D02;
const GL_PACK_SKIP_ROWS: GLenum = 0x0D03;
const GL_PACK_SKIP_PIXELS: GLenum = 0x0D04;
const GL_PACK_ALIGNMENT: GLenum = 0x0D05;
const GL_MAX_TEXTURE_SIZE: GLenum = 0x0D33;

const GL_TEXTURE_2D: GLenum = 0x0DE1;
const GL_UNSIGNED_BYTE: GLenum = 0x1401;
const GL_UNSIGNED_INT: GLenum = 0x1405;
const GL_FLOAT: GLenum = 0x1406;

const GL_INVERT: GLenum = 0x150A;
const GL_RGBA: GLenum = 0x1908;
const GL_FILL: GLenum = 0x1B02;
const GL_KEEP: GLenum = 0x1E00;
const GL_REPLACE: GLenum = 0x1E01;
const GL_INCR: GLenum = 0x1E02;

const GL_RENDERER: GLenum = 0x1F01;
const GL_VERSION: GLenum = 0x1F02;

const GL_NEAREST: GLenum = 0x2600;
const GL_LINEAR: GLenum = 0x2601;
const GL_LINEAR_MIPMAP_LINEAR: GLenum = 0x2703;
const GL_TEXTURE_MAG_FILTER: GLenum = 0x2800;
const GL_TEXTURE_MIN_FILTER: GLenum = 0x2801;
const GL_TEXTURE_WRAP_S: GLenum = 0x2802;
const GL_TEXTURE_WRAP_T: GLenum = 0x2803;

const GL_COLOR_BUFFER_BIT: GLbitfield = 0x0000_4000;
const GL_STENCIL_BUFFER_BIT: GLbitfield = 0x0000_0400;

const GL_FUNC_ADD: GLenum = 0x8006;
const GL_BLEND_EQUATION_RGB: GLenum = 0x8009;
const GL_RGBA8: GLenum = 0x8058;
const GL_TEXTURE_BINDING_2D: GLenum = 0x8069;
const GL_MULTISAMPLE: GLenum = 0x809D;
const GL_SAMPLE_ALPHA_TO_COVERAGE: GLenum = 0x809E;
const GL_SAMPLE_COVERAGE: GLenum = 0x80A0;
const GL_BLEND_DST_RGB: GLenum = 0x80C8;
const GL_BLEND_SRC_RGB: GLenum = 0x80C9;
const GL_BLEND_DST_ALPHA: GLenum = 0x80CA;
const GL_BLEND_SRC_ALPHA: GLenum = 0x80CB;
const GL_CLAMP_TO_EDGE: GLenum = 0x812F;
const GL_TEXTURE_BASE_LEVEL: GLenum = 0x813C;
const GL_TEXTURE_MAX_LEVEL: GLenum = 0x813D;
const GL_DEPTH_STENCIL_ATTACHMENT: GLenum = 0x821A;
const GL_TEXTURE0: GLenum = 0x84C0;
const GL_ACTIVE_TEXTURE: GLenum = 0x84E0;
const GL_TEXTURE_MAX_ANISOTROPY_EXT: GLenum = 0x84FE;
const GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT: GLenum = 0x84FF;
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
const GL_DYNAMIC_DRAW: GLenum = 0x88E8;
const GL_PIXEL_PACK_BUFFER: GLenum = 0x88EB;
const GL_PIXEL_UNPACK_BUFFER: GLenum = 0x88EC;
const GL_PIXEL_PACK_BUFFER_BINDING: GLenum = 0x88ED;
const GL_PIXEL_UNPACK_BUFFER_BINDING: GLenum = 0x88EF;
const GL_DEPTH24_STENCIL8: GLenum = 0x88F0;
const GL_SAMPLER_BINDING: GLenum = 0x8919;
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
const GL_FRAMEBUFFER: GLenum = 0x8D40;
const GL_RENDERBUFFER: GLenum = 0x8D41;
const GL_MAX_SAMPLES: GLenum = 0x8D57;
const GL_FRAMEBUFFER_SRGB: GLenum = 0x8DB9;
const GL_SAMPLE_MASK: GLenum = 0x8E51;

// Dynamically resolved GL 3.3 Core / GLES 3.0 function table.
#[derive(Clone, Copy)]
#[allow(non_snake_case)]
struct GlFns {
    glGetError: unsafe extern "system" fn() -> GLenum,
    glGetString: unsafe extern "system" fn(name: GLenum) -> *const u8,
    glGetIntegerv: unsafe extern "system" fn(pname: GLenum, data: *mut GLint),
    glGetFloatv: unsafe extern "system" fn(pname: GLenum, data: *mut GLfloat),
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
    glCullFace: unsafe extern "system" fn(mode: GLenum),
    glFrontFace: unsafe extern "system" fn(mode: GLenum),
    glPolygonMode: Option<unsafe extern "system" fn(face: GLenum, mode: GLenum)>,
    glStencilFunc: unsafe extern "system" fn(func: GLenum, r: GLint, mask: GLuint),
    glStencilFuncSeparate:
        unsafe extern "system" fn(face: GLenum, func: GLenum, r: GLint, mask: GLuint),
    glStencilOp: unsafe extern "system" fn(fail: GLenum, zfail: GLenum, zpass: GLenum),
    glStencilOpSeparate:
        unsafe extern "system" fn(face: GLenum, fail: GLenum, zfail: GLenum, zpass: GLenum),
    glStencilMask: unsafe extern "system" fn(mask: GLuint),
    glStencilMaskSeparate: unsafe extern "system" fn(face: GLenum, mask: GLuint),
    glClearColor: unsafe extern "system" fn(r: GLfloat, g: GLfloat, b: GLfloat, a: GLfloat),
    glClearStencil: unsafe extern "system" fn(s: GLint),
    glClear: unsafe extern "system" fn(mask: GLbitfield),
    glPixelStorei: unsafe extern "system" fn(pname: GLenum, param: GLint),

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
    glUniform1i: unsafe extern "system" fn(loc: GLint, v0: GLint),
    glUniform2i: unsafe extern "system" fn(loc: GLint, v0: GLint, v1: GLint),
    glUniform4i: unsafe extern "system" fn(loc: GLint, v0: GLint, v1: GLint, v2: GLint, v3: GLint),
    glUniform1f: unsafe extern "system" fn(loc: GLint, v0: GLfloat),
    glUniform2f: unsafe extern "system" fn(loc: GLint, v0: GLfloat, v1: GLfloat),
    glUniform3f: unsafe extern "system" fn(loc: GLint, v0: GLfloat, v1: GLfloat, v2: GLfloat),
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
    glDisableVertexAttribArray: unsafe extern "system" fn(index: GLuint),
    glVertexAttribPointer: unsafe extern "system" fn(
        index: GLuint,
        size: GLint,
        ty: GLenum,
        normalized: GLboolean,
        stride: GLsizei,
        pointer: *const c_void,
    ),
    glVertexAttribDivisor: unsafe extern "system" fn(index: GLuint, divisor: GLuint),

    glDrawArrays: unsafe extern "system" fn(mode: GLenum, first: GLint, count: GLsizei),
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

    glGenTextures: unsafe extern "system" fn(n: GLsizei, textures: *mut GLuint),
    glDeleteTextures: unsafe extern "system" fn(n: GLsizei, textures: *const GLuint),
    glActiveTexture: unsafe extern "system" fn(texture: GLenum),
    glBindTexture: unsafe extern "system" fn(target: GLenum, texture: GLuint),
    glTexImage2D: unsafe extern "system" fn(
        target: GLenum,
        level: GLint,
        internalformat: GLint,
        width: GLsizei,
        height: GLsizei,
        border: GLint,
        format: GLenum,
        ty: GLenum,
        pixels: *const c_void,
    ),
    glTexSubImage2D: unsafe extern "system" fn(
        target: GLenum,
        level: GLint,
        xoffset: GLint,
        yoffset: GLint,
        width: GLsizei,
        height: GLsizei,
        format: GLenum,
        ty: GLenum,
        pixels: *const c_void,
    ),
    glTexParameteri: unsafe extern "system" fn(target: GLenum, pname: GLenum, param: GLint),

    glGenSamplers: unsafe extern "system" fn(n: GLsizei, samplers: *mut GLuint),
    glDeleteSamplers: unsafe extern "system" fn(n: GLsizei, samplers: *const GLuint),
    glBindSampler: unsafe extern "system" fn(unit: GLuint, sampler: GLuint),
    glSamplerParameteri: unsafe extern "system" fn(sampler: GLuint, pname: GLenum, param: GLint),
    glSamplerParameterf: unsafe extern "system" fn(sampler: GLuint, pname: GLenum, param: GLfloat),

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
    glCheckFramebufferStatus: unsafe extern "system" fn(target: GLenum) -> GLenum,
    glBlitFramebuffer: unsafe extern "system" fn(
        srcX0: GLint,
        srcY0: GLint,
        srcX1: GLint,
        srcY1: GLint,
        dstX0: GLint,
        dstY0: GLint,
        dstX1: GLint,
        dstY1: GLint,
        mask: GLbitfield,
        filter: GLenum,
    ),

    glGenRenderbuffers: unsafe extern "system" fn(n: GLsizei, renderbuffers: *mut GLuint),
    glDeleteRenderbuffers: unsafe extern "system" fn(n: GLsizei, renderbuffers: *const GLuint),
    glBindRenderbuffer: unsafe extern "system" fn(target: GLenum, renderbuffer: GLuint),
    glRenderbufferStorage: unsafe extern "system" fn(
        target: GLenum,
        internalformat: GLenum,
        width: GLsizei,
        height: GLsizei,
    ),
    glRenderbufferStorageMultisample: unsafe extern "system" fn(
        target: GLenum,
        samples: GLsizei,
        internalformat: GLenum,
        width: GLsizei,
        height: GLsizei,
    ),
    glReadBuffer: unsafe extern "system" fn(src: GLenum),
    glReadPixels: unsafe extern "system" fn(
        x: GLint,
        y: GLint,
        width: GLsizei,
        height: GLsizei,
        format: GLenum,
        ty: GLenum,
        pixels: *mut c_void,
    ),
}

impl GlFns {
    unsafe fn load(
        loader: GlGetProcAddress,
        user: *mut c_void,
        is_gles: bool,
    ) -> Result<Self, String> {
        unsafe fn load_sym(
            loader: GlGetProcAddress,
            user: *mut c_void,
            sym: &CStr,
        ) -> Result<*const c_void, String> {
            let p = loader(sym.as_ptr(), user);
            let addr = p as usize;
            // On Windows, `wglGetProcAddress` may return 0, 1, 2, 3, or -1 for missing symbols.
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
            glGetFloatv: sym!(c"glGetFloatv"),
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
            glCullFace: sym!(c"glCullFace"),
            glFrontFace: sym!(c"glFrontFace"),
            glPolygonMode: if !is_gles {
                load_sym(loader, user, c"glPolygonMode")
                    .ok()
                    .map(|p| transmute(p))
            } else {
                None
            },
            glStencilFunc: sym!(c"glStencilFunc"),
            glStencilFuncSeparate: sym!(c"glStencilFuncSeparate"),
            glStencilOp: sym!(c"glStencilOp"),
            glStencilOpSeparate: sym!(c"glStencilOpSeparate"),
            glStencilMask: sym!(c"glStencilMask"),
            glStencilMaskSeparate: sym!(c"glStencilMaskSeparate"),
            glClearColor: sym!(c"glClearColor"),
            glClearStencil: sym!(c"glClearStencil"),
            glClear: sym!(c"glClear"),
            glPixelStorei: sym!(c"glPixelStorei"),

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
            glUniform1i: sym!(c"glUniform1i"),
            glUniform2i: sym!(c"glUniform2i"),
            glUniform4i: sym!(c"glUniform4i"),
            glUniform1f: sym!(c"glUniform1f"),
            glUniform2f: sym!(c"glUniform2f"),
            glUniform3f: sym!(c"glUniform3f"),
            glUniform4f: sym!(c"glUniform4f"),

            glGenVertexArrays: sym!(c"glGenVertexArrays"),
            glDeleteVertexArrays: sym!(c"glDeleteVertexArrays"),
            glBindVertexArray: sym!(c"glBindVertexArray"),
            glGenBuffers: sym!(c"glGenBuffers"),
            glDeleteBuffers: sym!(c"glDeleteBuffers"),
            glBindBuffer: sym!(c"glBindBuffer"),
            glBufferData: sym!(c"glBufferData"),
            glEnableVertexAttribArray: sym!(c"glEnableVertexAttribArray"),
            glDisableVertexAttribArray: sym!(c"glDisableVertexAttribArray"),
            glVertexAttribPointer: sym!(c"glVertexAttribPointer"),
            glVertexAttribDivisor: sym!(c"glVertexAttribDivisor"),

            glDrawArrays: sym!(c"glDrawArrays"),
            glDrawArraysInstanced: sym!(c"glDrawArraysInstanced"),
            glDrawElements: sym!(c"glDrawElements"),

            glGenTextures: sym!(c"glGenTextures"),
            glDeleteTextures: sym!(c"glDeleteTextures"),
            glActiveTexture: sym!(c"glActiveTexture"),
            glBindTexture: sym!(c"glBindTexture"),
            glTexImage2D: sym!(c"glTexImage2D"),
            glTexSubImage2D: sym!(c"glTexSubImage2D"),
            glTexParameteri: sym!(c"glTexParameteri"),

            glGenSamplers: sym!(c"glGenSamplers"),
            glDeleteSamplers: sym!(c"glDeleteSamplers"),
            glBindSampler: sym!(c"glBindSampler"),
            glSamplerParameteri: sym!(c"glSamplerParameteri"),
            glSamplerParameterf: sym!(c"glSamplerParameterf"),

            glGenFramebuffers: sym!(c"glGenFramebuffers"),
            glDeleteFramebuffers: sym!(c"glDeleteFramebuffers"),
            glBindFramebuffer: sym!(c"glBindFramebuffer"),
            glFramebufferTexture2D: sym!(c"glFramebufferTexture2D"),
            glFramebufferRenderbuffer: sym!(c"glFramebufferRenderbuffer"),
            glCheckFramebufferStatus: sym!(c"glCheckFramebufferStatus"),
            glBlitFramebuffer: sym!(c"glBlitFramebuffer"),

            glGenRenderbuffers: sym!(c"glGenRenderbuffers"),
            glDeleteRenderbuffers: sym!(c"glDeleteRenderbuffers"),
            glBindRenderbuffer: sym!(c"glBindRenderbuffer"),
            glRenderbufferStorage: sym!(c"glRenderbufferStorage"),
            glRenderbufferStorageMultisample: sym!(c"glRenderbufferStorageMultisample"),
            glReadBuffer: sym!(c"glReadBuffer"),
            glReadPixels: sym!(c"glReadPixels"),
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

const GLSL_HEADER_CORE: &str = "#version 330 core\n";
const GLSL_HEADER_ES: &str =
    "#version 300 es\nprecision highp float;\nprecision highp int;\nprecision highp sampler2D;\n";

const MESH_VS_BODY: &str = r#"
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

const MESH_FS_BODY: &str = r#"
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

const FULLSCREEN_VS_BODY: &str = r#"
void main() {
    int vid = gl_VertexID;
    vec2 corner = vec2(float((vid << 1) & 2), float(vid & 2));
    gl_Position = vec4(corner.x * 2.0 - 1.0, corner.y * 2.0 - 1.0, 0.0, 1.0);
}
"#;

const COMPOSITE_FS_BODY: &str = r#"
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

const LINE_VS_BODY: &str = r#"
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

const LINE_FS_BODY: &str = r#"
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

const POINT_VS_BODY: &str = r#"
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

const POINT_FS_BODY: &str = r#"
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

const DOWNSAMPLE_FS_BODY: &str = r#"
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

struct FullStateGuard {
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
    unsafe fn save(gl: GlFns, is_gles: bool) -> Self {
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

struct TexUploadGuard {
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
    unsafe fn save(gl: GlFns) -> Self {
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

struct ReadbackGuard {
    gl: GlFns,
    read_fbo: GLint,
    pixel_pack_buf: GLint,
    pack_align: GLint,
    pack_row_len: GLint,
    pack_skip_rows: GLint,
    pack_skip_pixels: GLint,
}

impl ReadbackGuard {
    unsafe fn save(gl: GlFns) -> Self {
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

struct BufferStateGuard {
    gl: GlFns,
    vao: GLint,
    array_buf: GLint,
}

impl BufferStateGuard {
    unsafe fn save(gl: GlFns) -> Self {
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

struct FboGuard {
    gl: GlFns,
    draw_fbo: GLint,
    read_fbo: GLint,
    renderbuffer: GLint,
    pixel_unpack_buf: GLint,
    active_tex: GLint,
    tex2d: GLint,
}

impl FboGuard {
    unsafe fn save(gl: GlFns) -> Self {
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

struct MeshProgram {
    prog: GLuint,
    u_transform: GLint,
    u_target_size: GLint,
    u_solid_rgba: GLint,
    u_mult_opacity: GLint,
    u_screen_flags: GLint,
    u_shader_flip: GLint,
    u_homog_row0: GLint,
    u_homog_row1: GLint,
    u_homog_row2: GLint,
}

struct CompositeProgram {
    prog: GLuint,
    u_modes: GLint,
    u_mult_opacity: GLint,
    u_screen_col: GLint,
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

struct DownsampleProgram {
    prog: GLuint,
    u_inv_src_size: GLint,
}

// ---------------------------------------------------------------------------
// GPU Resources
// ---------------------------------------------------------------------------

struct GlTextureEntry {
    tex: GLuint,
    width: u32,
    height: u32,
    mipmapped: bool,
    filtering: i32,
}

struct GlMesh {
    vao: GLuint,
    pos_vbo: GLuint,
    uv_vbo: GLuint,
    idx_ibo: GLuint,
    pos_count: u32,
    uv_count: u32,
    idx_count: u32,
}

struct GlOffscreen {
    fbo: GLuint,
    color_tex: GLuint,
    ds_rbo: GLuint,
    width: u32,
    height: u32,
    has_stencil: bool,
}

/// Native OpenGL render target (`OpenGlBackend::Target`).
pub struct OpenGlTarget {
    capacity_width: u32,
    capacity_height: u32,
    effective_samples: u32,
    effective_scale: u32,
    /// Resolved single-sampled `GL_RGBA8` color texture returned via `TargetInfo::native_texture`.
    resolve_tex: GLuint,
    resolve_fbo: GLuint,
    /// Multisampled color renderbuffer + FBO when `effective_samples > 1`.
    msaa_color_rbo: GLuint,
    msaa_fbo: GLuint,
    /// 2x supersampled single-sampled color texture + FBO when `effective_scale == 2`.
    ssaa_color_tex: GLuint,
    ssaa_fbo: GLuint,
    /// Depth24/Stencil8 renderbuffer attached to whichever FBO is the active Root draw target.
    ds_rbo: GLuint,
    _not_send_sync: PhantomData<*mut ()>,
}

impl OpenGlTarget {
    fn empty() -> Self {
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

/// Cross-platform OpenGL 3.3 Core & OpenGL ES 3.0 GPU backend.
pub struct OpenGlBackend {
    gl: GlFns,
    is_gles: bool,
    adapter_name: CString,
    max_samples: u32,
    max_texture_size: u32,

    prog_mesh: MeshProgram,
    prog_comp: CompositeProgram,
    prog_line: LineProgram,
    prog_point: PointProgram,
    prog_down: DownsampleProgram,

    vao_empty: GLuint,
    vao_inline: GLuint,
    inline_pos_vbo: GLuint,
    inline_uv_vbo: GLuint,
    inline_idx_ibo: GLuint,
    vao_line: GLuint,
    line_vbo: GLuint,
    vao_point: GLuint,
    point_vbo: GLuint,

    sampler_nearest: GLuint,
    sampler_bilinear: GLuint,
    sampler_trilinear: GLuint,
    sampler_aniso4: GLuint,
    sampler_aniso8: GLuint,
    sampler_aniso16: GLuint,
    dummy_tex: GLuint,

    next_tex_id: u32,
    textures: HashMap<u32, GlTextureEntry>,
    meshes: HashMap<u32, GlMesh>,
    layers: Vec<GlOffscreen>,
    mask_offscreen: Option<GlOffscreen>,
    snapshot_offscreen: Option<GlOffscreen>,

    upload_scratch: Vec<u8>,
    _not_send_sync: PhantomData<*mut ()>,
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

#[inline]
fn bgra_to_rgba_into<'a>(bgra: &[u8], scratch: &'a mut Vec<u8>) -> &'a [u8] {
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

unsafe fn link_program(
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

unsafe fn create_sampler(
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

unsafe fn create_rgba8_texture(gl: &GlFns, width: u32, height: u32) -> GLuint {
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

impl OpenGlBackend {
    /// Creates an OpenGL 3.3 Core (`is_gles == false`) or OpenGL ES 3.0 (`is_gles == true`)
    /// backend using the currently bound GL context and the host platform's already-loaded GL symbol
    /// resolver (WGL on Windows, GLX/EGL/RTLD_DEFAULT on Linux/Unix — never loading libraries from CWD).
    pub fn new_current(is_gles: bool) -> Result<Self, String> {
        #[cfg(target_os = "windows")]
        {
            type HMODULE = *mut c_void;
            type WglGetProcAddressFn = unsafe extern "system" fn(*const c_char) -> *const c_void;
            #[link(name = "kernel32")]
            extern "system" {
                fn GetModuleHandleA(module_name: *const c_char) -> HMODULE;
                fn GetProcAddress(module: HMODULE, proc_name: *const c_char) -> *mut c_void;
            }
            struct WinCurrentLoader {
                primary_mod: HMODULE,
                secondary_mod: HMODULE,
                get_proc: Option<WglGetProcAddressFn>,
            }
            unsafe extern "C" fn win_loader(sym: *const c_char, user: *mut c_void) -> *const c_void {
                let ctx = &*(user as *const WinCurrentLoader);
                if let Some(gp) = ctx.get_proc {
                    let p = gp(sym);
                    let addr = p as usize;
                    if addr != 0 && addr != 1 && addr != 2 && addr != 3 && addr != usize::MAX {
                        return p;
                    }
                }
                if !ctx.primary_mod.is_null() {
                    let p = GetProcAddress(ctx.primary_mod, sym);
                    if !p.is_null() {
                        return p as *const c_void;
                    }
                }
                if !ctx.secondary_mod.is_null() {
                    let p = GetProcAddress(ctx.secondary_mod, sym);
                    if !p.is_null() {
                        return p as *const c_void;
                    }
                }
                ptr::null()
            }
            let (primary_mod, secondary_mod, get_proc) = unsafe {
                if is_gles {
                    let egl = GetModuleHandleA(c"libEGL.dll".as_ptr());
                    let gles = GetModuleHandleA(c"libGLESv2.dll".as_ptr());
                    if !egl.is_null() || !gles.is_null() {
                        let gp_raw = if !egl.is_null() {
                            GetProcAddress(egl, c"eglGetProcAddress".as_ptr())
                        } else {
                            ptr::null_mut()
                        };
                        let gp = if gp_raw.is_null() {
                            None
                        } else {
                            Some(std::mem::transmute::<*mut c_void, WglGetProcAddressFn>(gp_raw))
                        };
                        (gles, egl, gp)
                    } else {
                        let opengl32 = GetModuleHandleA(c"opengl32.dll".as_ptr());
                        if opengl32.is_null() {
                            return Err("Neither libEGL.dll/libGLESv2.dll nor opengl32.dll is loaded in the current process".to_string());
                        }
                        let wgl_raw = GetProcAddress(opengl32, c"wglGetProcAddress".as_ptr());
                        let gp = (!wgl_raw.is_null())
                            .then(|| std::mem::transmute::<*mut c_void, WglGetProcAddressFn>(wgl_raw));
                        (opengl32, ptr::null_mut(), gp)
                    }
                } else {
                    let opengl32 = GetModuleHandleA(c"opengl32.dll".as_ptr());
                    if opengl32.is_null() {
                        return Err("opengl32.dll is not loaded in the current process".to_string());
                    }
                    let wgl_raw = GetProcAddress(opengl32, c"wglGetProcAddress".as_ptr());
                    let gp = (!wgl_raw.is_null())
                        .then(|| std::mem::transmute::<*mut c_void, WglGetProcAddressFn>(wgl_raw));
                    (opengl32, ptr::null_mut(), gp)
                }
            };
            let mut state = WinCurrentLoader {
                primary_mod,
                secondary_mod,
                get_proc,
            };
            Self::new(Some(win_loader), (&mut state as *mut WinCurrentLoader).cast(), is_gles)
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
            unsafe extern "C" fn macos_loader(sym: *const c_char, user: *mut c_void) -> *const c_void {
                let handle = user;
                if !handle.is_null() {
                    let p = dlsym(handle, sym);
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
                let result = Self::new(Some(macos_loader), h, is_gles);
                if !h.is_null() {
                    dlclose(h);
                }
                result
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
            #[cfg(all(target_os = "android", target_pointer_width = "32"))]
            const RTLD_DEFAULT: *mut c_void = (-1isize) as *mut c_void;
            #[cfg(not(all(target_os = "android", target_pointer_width = "32")))]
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
            struct UnixCurrentLoader {
                get_proc: Option<GlxOrEglGetProcFn>,
                core_handle: *mut c_void,
                loader_handle: *mut c_void,
            }
            unsafe extern "C" fn unix_loader(sym: *const c_char, user: *mut c_void) -> *const c_void {
                let ctx = &*(user as *const UnixCurrentLoader);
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

                // Detect whether the calling thread currently holds an active EGL or GLX context so
                // Wayland desktop-GL (EGL) contexts do not mistakenly resolve via GLX.
                let prefer_egl = if is_gles {
                    true
                } else {
                    let egl_cur = dlsym(RTLD_DEFAULT, c"eglGetCurrentContext".as_ptr());
                    let glx_cur = dlsym(RTLD_DEFAULT, c"glXGetCurrentContext".as_ptr());
                    let has_egl = !egl_cur.is_null()
                        && !std::mem::transmute::<*mut c_void, CurrentCtxFn>(egl_cur)().is_null();
                    let has_glx = !glx_cur.is_null()
                        && !std::mem::transmute::<*mut c_void, CurrentCtxFn>(glx_cur)().is_null();
                    has_egl && !has_glx
                };

                let resolve_in = |handle: *mut c_void| -> Option<GlxOrEglGetProcFn> {
                    let names: &[&CStr] = if prefer_egl {
                        &[c"eglGetProcAddress", c"glXGetProcAddressARB", c"glXGetProcAddress"]
                    } else {
                        &[c"glXGetProcAddressARB", c"glXGetProcAddress", c"eglGetProcAddress"]
                    };
                    for name in names {
                        let p = dlsym(handle, name.as_ptr());
                        if !p.is_null() {
                            return Some(std::mem::transmute::<*mut c_void, GlxOrEglGetProcFn>(p));
                        }
                    }
                    None
                };
                let mut get_proc = resolve_in(RTLD_DEFAULT);
                if get_proc.is_none() && RTLD_NOLOAD != 0 {
                    let candidates: &[&CStr] = if prefer_egl {
                        &[c"libEGL.so.1", c"libEGL.so", c"libGLESv3.so", c"libGLESv2.so.2", c"libGLESv2.so", c"libGL.so.1"]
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
                // Open already-loaded core GL/GLES library so core functions resolve even when
                // eglGetProcAddress lacks EGL_KHR_get_all_proc_addresses.
                if RTLD_NOLOAD != 0 {
                    let core_candidates: &[&CStr] = if is_gles {
                        &[c"libGLESv3.so", c"libGLESv2.so.2", c"libGLESv2.so", c"libGL.so.1"]
                    } else {
                        &[c"libOpenGL.so.0", c"libGL.so.1", c"libGL.so"]
                    };
                    for lib in core_candidates {
                        let h = dlopen(lib.as_ptr(), RTLD_LAZY | RTLD_NOLOAD);
                        if !h.is_null() {
                            core_handle = h;
                            break;
                        }
                    }
                }
                let mut state = UnixCurrentLoader {
                    get_proc,
                    core_handle,
                    loader_handle,
                };
                let result = Self::new(
                    Some(unix_loader),
                    (&mut state as *mut UnixCurrentLoader).cast(),
                    is_gles,
                );
                if !core_handle.is_null() {
                    dlclose(core_handle);
                }
                if !loader_handle.is_null() {
                    dlclose(loader_handle);
                }
                result
            }
        }
        #[cfg(not(any(
            target_os = "windows",
            target_os = "macos",
            all(unix, not(any(target_os = "macos", target_os = "ios")))
        )))]
        {
            let _ = is_gles;
            Err("Current-context OpenGL auto-loader is not supported on this target".to_string())
        }
    }

    /// Creates an OpenGL 3.3 Core (`is_gles == false`) or OpenGL ES 3.0 (`is_gles == true`)
    /// backend using the currently bound GL context and the supplied symbol loader.
    pub fn new(
        loader: Option<GlGetProcAddress>,
        user: *mut c_void,
        is_gles: bool,
    ) -> Result<Self, String> {
        let loader = loader.ok_or_else(|| "OpenGL proc address loader is null".to_string())?;
        unsafe {
            let gl = GlFns::load(loader, user, is_gles)?;
            if (gl.glGetString)(GL_VERSION).is_null() {
                return Err(
                    "OpenGL context is not current (glGetString(GL_VERSION) returned null)"
                        .to_string(),
                );
            }
            gl.drain_errors();

            let renderer_ptr = (gl.glGetString)(GL_RENDERER);
            let adapter_str = if !renderer_ptr.is_null() {
                CStr::from_ptr(renderer_ptr as *const c_char)
                    .to_string_lossy()
                    .into_owned()
            } else if is_gles {
                "OpenGL ES 3.0".to_string()
            } else {
                "OpenGL 3.3 Core".to_string()
            };
            let adapter_name = CString::new(adapter_str.replace('\0', ""))
                .unwrap_or_else(|_| CString::new("OpenGL").unwrap());

            let max_samples = (gl.get_int(GL_MAX_SAMPLES).max(1)) as u32;
            let max_texture_size = (gl.get_int(GL_MAX_TEXTURE_SIZE).max(2048)) as u32;

            // Probe anisotropic filtering safely without leaving GL errors behind.
            let mut max_aniso: GLfloat = 1.0;
            (gl.glGetFloatv)(GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT, &mut max_aniso);
            if (gl.glGetError)() != GL_NO_ERROR || !max_aniso.is_finite() || max_aniso < 1.0 {
                max_aniso = 1.0;
            }
            gl.drain_errors();

            let _guard = FullStateGuard::save(gl, is_gles);
            let header = if is_gles {
                GLSL_HEADER_ES
            } else {
                GLSL_HEADER_CORE
            };

            let p_mesh = link_program(&gl, header, MESH_VS_BODY, MESH_FS_BODY)?;
            let p_comp = match link_program(&gl, header, FULLSCREEN_VS_BODY, COMPOSITE_FS_BODY) {
                Ok(p) => p,
                Err(e) => {
                    (gl.glDeleteProgram)(p_mesh);
                    return Err(e);
                }
            };
            let p_line = match link_program(&gl, header, LINE_VS_BODY, LINE_FS_BODY) {
                Ok(p) => p,
                Err(e) => {
                    (gl.glDeleteProgram)(p_mesh);
                    (gl.glDeleteProgram)(p_comp);
                    return Err(e);
                }
            };
            let p_point = match link_program(&gl, header, POINT_VS_BODY, POINT_FS_BODY) {
                Ok(p) => p,
                Err(e) => {
                    (gl.glDeleteProgram)(p_mesh);
                    (gl.glDeleteProgram)(p_comp);
                    (gl.glDeleteProgram)(p_line);
                    return Err(e);
                }
            };
            let p_down = match link_program(&gl, header, FULLSCREEN_VS_BODY, DOWNSAMPLE_FS_BODY) {
                Ok(p) => p,
                Err(e) => {
                    (gl.glDeleteProgram)(p_mesh);
                    (gl.glDeleteProgram)(p_comp);
                    (gl.glDeleteProgram)(p_line);
                    (gl.glDeleteProgram)(p_point);
                    return Err(e);
                }
            };

            // Bind static texture-unit sampler uniforms once per program.
            (gl.glUseProgram)(p_mesh);
            (gl.glUniform1i)((gl.glGetUniformLocation)(p_mesh, c"u_tex0".as_ptr()), 0);
            (gl.glUniform1i)(
                (gl.glGetUniformLocation)(p_mesh, c"u_mask_tex".as_ptr()),
                1,
            );
            (gl.glUniform1i)(
                (gl.glGetUniformLocation)(p_mesh, c"u_surf_tex".as_ptr()),
                2,
            );
            let prog_mesh = MeshProgram {
                prog: p_mesh,
                u_transform: (gl.glGetUniformLocation)(p_mesh, c"u_transform".as_ptr()),
                u_target_size: (gl.glGetUniformLocation)(p_mesh, c"u_target_size".as_ptr()),
                u_solid_rgba: (gl.glGetUniformLocation)(p_mesh, c"u_solid_rgba".as_ptr()),
                u_mult_opacity: (gl.glGetUniformLocation)(p_mesh, c"u_mult_opacity".as_ptr()),
                u_screen_flags: (gl.glGetUniformLocation)(p_mesh, c"u_screen_flags".as_ptr()),
                u_shader_flip: (gl.glGetUniformLocation)(p_mesh, c"u_shader_flip".as_ptr()),
                u_homog_row0: (gl.glGetUniformLocation)(p_mesh, c"u_homog_row0".as_ptr()),
                u_homog_row1: (gl.glGetUniformLocation)(p_mesh, c"u_homog_row1".as_ptr()),
                u_homog_row2: (gl.glGetUniformLocation)(p_mesh, c"u_homog_row2".as_ptr()),
            };

            (gl.glUseProgram)(p_comp);
            (gl.glUniform1i)(
                (gl.glGetUniformLocation)(p_comp, c"u_layer_tex".as_ptr()),
                0,
            );
            (gl.glUniform1i)(
                (gl.glGetUniformLocation)(p_comp, c"u_dest_tex".as_ptr()),
                1,
            );
            (gl.glUniform1i)(
                (gl.glGetUniformLocation)(p_comp, c"u_mask_tex".as_ptr()),
                2,
            );
            let prog_comp = CompositeProgram {
                prog: p_comp,
                u_modes: (gl.glGetUniformLocation)(p_comp, c"u_modes".as_ptr()),
                u_mult_opacity: (gl.glGetUniformLocation)(p_comp, c"u_mult_opacity".as_ptr()),
                u_screen_col: (gl.glGetUniformLocation)(p_comp, c"u_screen_col".as_ptr()),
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

            (gl.glUseProgram)(p_down);
            (gl.glUniform1i)((gl.glGetUniformLocation)(p_down, c"u_tex0".as_ptr()), 0);
            let prog_down = DownsampleProgram {
                prog: p_down,
                u_inv_src_size: (gl.glGetUniformLocation)(p_down, c"u_inv_src_size".as_ptr()),
            };

            // VAOs & streaming VBOs
            let mut vaos = [0u32; 4];
            (gl.glGenVertexArrays)(4, vaos.as_mut_ptr());
            let [vao_empty, vao_inline, vao_line, vao_point] = vaos;

            let mut bufs = [0u32; 5];
            (gl.glGenBuffers)(5, bufs.as_mut_ptr());
            let [inline_pos_vbo, inline_uv_vbo, inline_idx_ibo, line_vbo, point_vbo] = bufs;

            (gl.glBindVertexArray)(vao_inline);
            (gl.glBindBuffer)(GL_ARRAY_BUFFER, inline_pos_vbo);
            (gl.glEnableVertexAttribArray)(0);
            (gl.glVertexAttribPointer)(0, 2, GL_FLOAT, 0, 8, ptr::null());
            (gl.glBindBuffer)(GL_ARRAY_BUFFER, inline_uv_vbo);
            (gl.glEnableVertexAttribArray)(1);
            (gl.glVertexAttribPointer)(1, 2, GL_FLOAT, 0, 8, ptr::null());
            (gl.glBindBuffer)(GL_ELEMENT_ARRAY_BUFFER, inline_idx_ibo);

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

            // Samplers
            let sampler_nearest = create_sampler(&gl, GL_NEAREST, GL_NEAREST, 1.0);
            let sampler_bilinear = create_sampler(&gl, GL_LINEAR, GL_LINEAR, 1.0);
            let sampler_trilinear = create_sampler(&gl, GL_LINEAR_MIPMAP_LINEAR, GL_LINEAR, 1.0);
            let sampler_aniso4 =
                create_sampler(&gl, GL_LINEAR_MIPMAP_LINEAR, GL_LINEAR, 4.0f32.min(max_aniso));
            let sampler_aniso8 =
                create_sampler(&gl, GL_LINEAR_MIPMAP_LINEAR, GL_LINEAR, 8.0f32.min(max_aniso));
            let sampler_aniso16 = create_sampler(
                &gl,
                GL_LINEAR_MIPMAP_LINEAR,
                GL_LINEAR,
                16.0f32.min(max_aniso),
            );

            // 1x1 transparent dummy texture for unbound slots
            let mut dummy_tex: GLuint = 0;
            (gl.glGenTextures)(1, &mut dummy_tex);
            (gl.glActiveTexture)(GL_TEXTURE0);
            (gl.glBindTexture)(GL_TEXTURE_2D, dummy_tex);
            (gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST as GLint);
            (gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST as GLint);
            (gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE as GLint);
            (gl.glTexParameteri)(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE as GLint);
            let zero_px = [0u8; 4];
            {
                let _tg = TexUploadGuard::save(gl);
                (gl.glBindTexture)(GL_TEXTURE_2D, dummy_tex);
                (gl.glTexImage2D)(
                    GL_TEXTURE_2D,
                    0,
                    GL_RGBA8 as GLint,
                    1,
                    1,
                    0,
                    GL_RGBA,
                    GL_UNSIGNED_BYTE,
                    zero_px.as_ptr() as *const c_void,
                );
            }

            drop(_guard);
            Ok(Self {
                gl,
                is_gles,
                adapter_name,
                max_samples,
                max_texture_size,
                prog_mesh,
                prog_comp,
                prog_line,
                prog_point,
                prog_down,
                vao_empty,
                vao_inline,
                inline_pos_vbo,
                inline_uv_vbo,
                inline_idx_ibo,
                vao_line,
                line_vbo,
                vao_point,
                point_vbo,
                sampler_nearest,
                sampler_bilinear,
                sampler_trilinear,
                sampler_aniso4,
                sampler_aniso8,
                sampler_aniso16,
                dummy_tex,
                next_tex_id: 1,
                textures: HashMap::new(),
                meshes: HashMap::new(),
                layers: Vec::new(),
                mask_offscreen: None,
                snapshot_offscreen: None,
                upload_scratch: Vec::new(),
                _not_send_sync: PhantomData,
            })
        }
    }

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

    unsafe fn destroy_offscreen(&self, off: GlOffscreen) {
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
            StencilMode::InvertEvenOdd => {
                (gl.glEnable)(GL_STENCIL_TEST);
                (gl.glStencilFunc)(GL_ALWAYS, 0, 0xFF);
                (gl.glStencilMask)(0xFF);
                (gl.glStencilOp)(GL_KEEP, GL_KEEP, GL_INVERT);
            }
            StencilMode::CoverEvenOddAndZero => {
                (gl.glEnable)(GL_STENCIL_TEST);
                (gl.glStencilFunc)(GL_NOTEQUAL, 0, 0xFF);
                (gl.glStencilMask)(0xFF);
                (gl.glStencilOp)(GL_ZERO, GL_ZERO, GL_ZERO);
            }
        }
    }

    unsafe fn apply_once_stencil(&self, once_stencil: bool, has_stencil: bool) {
        let gl = &self.gl;
        if once_stencil && has_stencil {
            (gl.glEnable)(GL_STENCIL_TEST);
            (gl.glStencilFunc)(GL_EQUAL, 0, 0xFF);
            (gl.glStencilMask)(0xFF);
            (gl.glStencilOp)(GL_KEEP, GL_KEEP, GL_INCR);
        } else {
            (gl.glDisable)(GL_STENCIL_TEST);
        }
    }
}

impl Drop for OpenGlBackend {
    fn drop(&mut self) {
        unsafe {
            let gl = &self.gl;
            // Guard against segfaults if the host window/Skiko already destroyed or unbound the GL context.
            if (gl.glGetString)(GL_VERSION).is_null() {
                return;
            }
            for (_, t) in self.textures.drain() {
                if t.tex != 0 {
                    (gl.glDeleteTextures)(1, &t.tex);
                }
            }
            for (_, m) in self.meshes.drain() {
                if m.vao != 0 {
                    (gl.glDeleteVertexArrays)(1, &m.vao);
                }
                let bufs = [m.pos_vbo, m.uv_vbo, m.idx_ibo];
                (gl.glDeleteBuffers)(3, bufs.as_ptr());
            }
            let layers = std::mem::take(&mut self.layers);
            for l in layers {
                self.destroy_offscreen(l);
            }
            if let Some(m) = self.mask_offscreen.take() {
                self.destroy_offscreen(m);
            }
            if let Some(s) = self.snapshot_offscreen.take() {
                self.destroy_offscreen(s);
            }
            if self.dummy_tex != 0 {
                (gl.glDeleteTextures)(1, &self.dummy_tex);
            }
            let samplers = [
                self.sampler_nearest,
                self.sampler_bilinear,
                self.sampler_trilinear,
                self.sampler_aniso4,
                self.sampler_aniso8,
                self.sampler_aniso16,
            ];
            (gl.glDeleteSamplers)(samplers.len() as GLsizei, samplers.as_ptr());
            let vaos = [self.vao_empty, self.vao_inline, self.vao_line, self.vao_point];
            (gl.glDeleteVertexArrays)(vaos.len() as GLsizei, vaos.as_ptr());
            let bufs = [
                self.inline_pos_vbo,
                self.inline_uv_vbo,
                self.inline_idx_ibo,
                self.line_vbo,
                self.point_vbo,
            ];
            (gl.glDeleteBuffers)(bufs.len() as GLsizei, bufs.as_ptr());
            (gl.glDeleteProgram)(self.prog_mesh.prog);
            (gl.glDeleteProgram)(self.prog_comp.prog);
            (gl.glDeleteProgram)(self.prog_line.prog);
            (gl.glDeleteProgram)(self.prog_point.prog);
            (gl.glDeleteProgram)(self.prog_down.prog);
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
                    LowOp::DrawLines {
                        seg_offset,
                        seg_count,
                        transform,
                        width_px,
                        color_premul,
                        once_stencil,
                        scissor,
                    } => {
                        if seg_count == 0 || scissor[2] == 0 || scissor[3] == 0 {
                            continue;
                        }
        let Some(seg_slice) = seg_count
            .checked_mul(4)
            .and_then(|n| seg_offset.checked_add(n))
            .and_then(|end| scratch.floats.get(seg_offset..end))
        else {
            continue;
        };
                        (self.gl.glBindVertexArray)(self.vao_line);
                        (self.gl.glBindBuffer)(GL_ARRAY_BUFFER, self.line_vbo);
                        (self.gl.glBufferData)(
                            GL_ARRAY_BUFFER,
                            std::mem::size_of_val(seg_slice) as GLsizeiptr,
                            seg_slice.as_ptr() as *const c_void,
                            GL_STREAM_DRAW,
                        );

                        self.apply_blend(Some(HwBlend::SourceOver));
                        self.apply_cull(CullMode::None);
                        self.apply_once_stencil(once_stencil, active_has_stencil);
                        (self.gl.glColorMask)(1, 1, 1, 1);
                        (self.gl.glEnable)(GL_SCISSOR_TEST);
                        (self.gl.glScissor)(
                            scissor[0] as GLint,
                            scissor[1] as GLint,
                            scissor[2] as GLsizei,
                            scissor[3] as GLsizei,
                        );

                        let pl = &self.prog_line;
                        (self.gl.glUseProgram)(pl.prog);
                        (self.gl.glUniform4f)(
                            pl.u_transform,
                            transform[0],
                            transform[1],
                            transform[2],
                            transform[3],
                        );
                        (self.gl.glUniform2f)(pl.u_target_size, draw_w as f32, draw_h as f32);
                        (self.gl.glUniform1f)(pl.u_width_px, width_px);
                        (self.gl.glUniform1f)(pl.u_once_flag, if once_stencil { 1.0 } else { 0.0 });
                        (self.gl.glUniform4f)(
                            pl.u_color_premul,
                            color_premul[0],
                            color_premul[1],
                            color_premul[2],
                            color_premul[3],
                        );

                        (self.gl.glDrawArraysInstanced)(
                            GL_TRIANGLE_STRIP,
                            0,
                            4,
                            seg_count as GLsizei,
                        );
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
                        if pt_count == 0 || scissor[2] == 0 || scissor[3] == 0 {
                            continue;
                        }
                        let pt_slice = &scratch.floats[pt_offset..pt_offset + pt_count * 2];
                        (self.gl.glBindVertexArray)(self.vao_point);
                        (self.gl.glBindBuffer)(GL_ARRAY_BUFFER, self.point_vbo);
                        (self.gl.glBufferData)(
                            GL_ARRAY_BUFFER,
                            std::mem::size_of_val(pt_slice) as GLsizeiptr,
                            pt_slice.as_ptr() as *const c_void,
                            GL_STREAM_DRAW,
                        );

                        self.apply_blend(Some(HwBlend::SourceOver));
                        self.apply_cull(CullMode::None);
                        self.apply_once_stencil(once_stencil, active_has_stencil);
                        (self.gl.glColorMask)(1, 1, 1, 1);
                        (self.gl.glEnable)(GL_SCISSOR_TEST);
                        (self.gl.glScissor)(
                            scissor[0] as GLint,
                            scissor[1] as GLint,
                            scissor[2] as GLsizei,
                            scissor[3] as GLsizei,
                        );

                        let pp = &self.prog_point;
                        (self.gl.glUseProgram)(pp.prog);
                        (self.gl.glUniform4f)(
                            pp.u_transform,
                            transform[0],
                            transform[1],
                            transform[2],
                            transform[3],
                        );
                        (self.gl.glUniform2f)(pp.u_target_size, draw_w as f32, draw_h as f32);
                        (self.gl.glUniform1f)(pp.u_radius_px, radius_px);
                        (self.gl.glUniform1f)(pp.u_ring_px, ring_px);
                        (self.gl.glUniform1f)(pp.u_once_flag, if once_stencil { 1.0 } else { 0.0 });
                        (self.gl.glUniform4f)(
                            pp.u_fill_premul,
                            fill_premul[0],
                            fill_premul[1],
                            fill_premul[2],
                            fill_premul[3],
                        );
                        (self.gl.glUniform4f)(
                            pp.u_stroke_premul,
                            stroke_premul[0],
                            stroke_premul[1],
                            stroke_premul[2],
                            stroke_premul[3],
                        );

                        (self.gl.glDrawArraysInstanced)(
                            GL_TRIANGLE_STRIP,
                            0,
                            4,
                            pt_count as GLsizei,
                        );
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

// ---------------------------------------------------------------------------
// Platform-Independent Unit Tests
// ---------------------------------------------------------------------------

#[cfg(test)]
mod common_tests {
    use super::*;

    #[test]
    fn opengl_rejects_null_loader_and_missing_symbols() {
        let err = OpenGlBackend::new(None, ptr::null_mut(), false)
            .err()
            .expect("None loader must return Err");
        assert!(err.contains("null"), "unexpected err: {err}");

        unsafe extern "C" fn null_proc(_sym: *const c_char, _user: *mut c_void) -> *const c_void {
            ptr::null()
        }
        let err2 = OpenGlBackend::new(Some(null_proc), ptr::null_mut(), true)
            .err()
            .expect("missing symbols must return Err");
        assert!(err2.contains("gl"), "unexpected err: {err2}");
    }
}

// ---------------------------------------------------------------------------
// Hardware OpenGL 3.3 Core Tests (Windows WGL)
// ---------------------------------------------------------------------------

#[cfg(all(test, target_os = "windows"))]
mod tests {
    use super::*;
    use crate::gpu::driver_turn::DriverTurn;
    use crate::gpu::{
        software::SoftwareBackend, GpuEngine, CMD_BEGIN_GROUP, CMD_DRAW_LEAF, CMD_END_GROUP,
        CMD_FILL_BATCH, CMD_LINE_BATCH, CMD_POINT_BATCH, CMD_POLYLINE_BATCH, CMD_TEXTURE_QUAD,
        LEAF_FLAG_CULL_BACKFACES, LEAF_FLAG_INVERT_MASK, PIXEL_RGBA8_PREMUL, PIXEL_RGBA8_STRAIGHT,
        QUAD_FLAG_NEAREST_MAG,
    };

    const GL_CCW: GLenum = 0x0901;
    const GL_LINE: GLenum = 0x1B01;

    type HWND = *mut c_void;
    type HDC = *mut c_void;
    type HGLRC = *mut c_void;
    type HMODULE = *mut c_void;
    type BOOL = i32;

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
                c"p2l_gl33_test".as_ptr(),
                0x8000_0000, // WS_POPUP (hidden)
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
                dwFlags: 0x0004 | 0x0020 | 0x0001, // PFD_DRAW_TO_WINDOW | PFD_SUPPORT_OPENGL | PFD_DOUBLEBUFFER
                iPixelType: 0,                     // PFD_TYPE_RGBA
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
                iLayerType: 0, // PFD_MAIN_PLANE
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
            const WGL_CONTEXT_MAJOR_VERSION_ARB: i32 = 0x2091;
            const WGL_CONTEXT_MINOR_VERSION_ARB: i32 = 0x2092;
            const WGL_CONTEXT_PROFILE_MASK_ARB: i32 = 0x9126;
            const WGL_CONTEXT_CORE_PROFILE_BIT_ARB: i32 = 0x0001;
            let attribs = [
                WGL_CONTEXT_MAJOR_VERSION_ARB,
                3,
                WGL_CONTEXT_MINOR_VERSION_ARB,
                3,
                WGL_CONTEXT_PROFILE_MASK_ARB,
                WGL_CONTEXT_CORE_PROFILE_BIT_ARB,
                0,
            ];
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
            if opengl32.is_null() {
                wglMakeCurrent(ptr::null_mut(), ptr::null_mut());
                wglDeleteContext(core);
                ReleaseDC(hwnd, hdc);
                DestroyWindow(hwnd);
                return None;
            }
            Some(Self {
                hwnd,
                hdc,
                hglrc: core,
                opengl32,
            })
        }

        unsafe extern "C" fn proc_loader(sym: *const c_char, user: *mut c_void) -> *const c_void {
            let p = wglGetProcAddress(sym);
            let addr = p as usize;
            if addr != 0 && addr != 1 && addr != 2 && addr != 3 && addr != usize::MAX {
                return p;
            }
            GetProcAddress(user as HMODULE, sym) as *const c_void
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

    fn push_leaf(
        words: &mut Vec<u32>,
        mesh_id: u32,
        texture_id: u32,
        blend_mode: u32,
        flags: u32,
        opacity: f32,
        masks: &[(u32, u32)],
    ) {
        words.push(CMD_DRAW_LEAF);
        words.push(mesh_id);
        words.push(texture_id);
        words.push(blend_mode);
        words.push(0); // alpha_mode
        words.push(flags);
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
    fn opengl_hardware_multi_frame_msaa_ssaa_and_software_parity() {
        let _turn = DriverTurn::take();
        unsafe {
            let Some(ctx) = WglCore33Context::create() else {
                return;
            };
            let backend = OpenGlBackend::new(
                Some(WglCore33Context::proc_loader),
                ctx.opengl32,
                false,
            )
            .expect("OpenGlBackend::new must succeed on WGL Core 3.3 context");
            assert_eq!(backend.backend_kind(), BACKEND_OPENGL);
            assert!(!backend.adapter_name_cstr().to_bytes().is_empty());

            let mut ogl = GpuEngine::new(backend);
            let mut sw = GpuEngine::new(SoftwareBackend::new());

            let mut red = vec![0u8; 16 * 16 * 4];
            let mut blue = vec![0u8; 16 * 16 * 4];
            let mut mask = vec![0u8; 16 * 16 * 4];
            for i in 0..(16 * 16) {
                red[i * 4] = 220;
                red[i * 4 + 1] = 40;
                red[i * 4 + 2] = 60;
                red[i * 4 + 3] = 255;
                blue[i * 4] = 40;
                blue[i * 4 + 1] = 120;
                blue[i * 4 + 2] = 240;
                blue[i * 4 + 3] = 255;
                let x = i % 16;
                let a = if x < 8 { 255 } else { 0 };
                mask[i * 4] = 255;
                mask[i * 4 + 1] = 255;
                mask[i * 4 + 2] = 255;
                mask[i * 4 + 3] = a;
            }

            let gl_red = ogl
                .upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR)
                .unwrap();
            let gl_blue = ogl
                .upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR)
                .unwrap();
            let gl_mask = ogl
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

            let mut patch = vec![0u8; 4 * 4 * 4];
            for p in patch.chunks_exact_mut(4) {
                p.copy_from_slice(&[220, 40, 60, 255]);
            }
            assert!(ogl.update_texture(gl_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
            assert!(sw.update_texture(sw_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));

            let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
            let idx = [0u32, 2, 1, 1, 2, 3];
            let full_pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
            assert!(ogl.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(ogl.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));

            let mut gl_tgt = ogl.backend.create_target().unwrap();
            let mut sw_tgt = sw.backend.create_target().unwrap();

            for frame in 0..96u32 {
                let (w, h, samples, scale) = match frame / 24 {
                    0 => (64, 64, 0, 1),
                    1 => (64, 64, 4, 1),
                    2 => (64, 64, 0, 2),
                    _ => (96, 80, 0, 1),
                };
                let dx = (frame % 8) as f32;
                let moving_pos = [
                    8.0 + dx,
                    8.0,
                    48.0 + dx,
                    8.0,
                    8.0 + dx,
                    48.0,
                    48.0 + dx,
                    48.0,
                ];
                assert!(ogl.sync_mesh(2, Some(&moving_pos), None, None));
                assert!(sw.sync_mesh(2, Some(&moving_pos), None, None));

                let info = ogl
                    .backend
                    .ensure_target(&mut gl_tgt, w, h, samples, scale)
                    .expect("ensure_target failed");
                assert_ne!(info.native_texture, 0);
                assert_eq!(info.native_format, GL_RGBA8 as i32);
                let _ = sw.backend.ensure_target(&mut sw_tgt, w, h, 0, info.effective_scale);

                let mut cmds = Vec::new();
                push_leaf(&mut cmds, 1, gl_red, 0, 0, 1.0, &[]);
                cmds.push(CMD_BEGIN_GROUP);
                cmds.push(3); // LinearDodge/Add composite
                cmds.push(0);
                cmds.push(0);
                cmds.push(0.85f32.to_bits());
                cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
                cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
                cmds.push(1);
                cmds.push(1);
                cmds.push(gl_mask);
                push_leaf(&mut cmds, 2, gl_blue, 0, 0, 1.0, &[]);
                cmds.push(CMD_END_GROUP);
                cmds.push(CMD_LINE_BATCH);
                cmds.push(0xFFFF_FFFF);
                cmds.push(2.0f32.to_bits());
                cmds.push(1);
                for f in [4.0f32, 60.0, 60.0, 60.0] {
                    cmds.push(f.to_bits());
                }

                assert!(ogl.draw_canvas_scene(
                    &mut gl_tgt,
                    info.effective_scale,
                    w,
                    h,
                    [1.0, 0.0, 1.0, 0.0],
                    &cmds,
                ));

                if frame == 23 || frame == 47 || frame == 71 || frame == 95 {
                    let mut sw_cmds = Vec::new();
                    push_leaf(&mut sw_cmds, 1, sw_red, 0, 0, 1.0, &[]);
                    sw_cmds.push(CMD_BEGIN_GROUP);
                    sw_cmds.push(3);
                    sw_cmds.push(0);
                    sw_cmds.push(0);
                    sw_cmds.push(0.85f32.to_bits());
                    sw_cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
                    sw_cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
                    sw_cmds.push(1);
                    sw_cmds.push(1);
                    sw_cmds.push(sw_mask);
                    push_leaf(&mut sw_cmds, 2, sw_blue, 0, 0, 1.0, &[]);
                    sw_cmds.push(CMD_END_GROUP);
                    sw_cmds.push(CMD_LINE_BATCH);
                    sw_cmds.push(0xFFFF_FFFF);
                    sw_cmds.push(2.0f32.to_bits());
                    sw_cmds.push(1);
                    for f in [4.0f32, 60.0, 60.0, 60.0] {
                        sw_cmds.push(f.to_bits());
                    }
                    assert!(sw.draw_canvas_scene(
                        &mut sw_tgt,
                        info.effective_scale,
                        w,
                        h,
                        [1.0, 0.0, 1.0, 0.0],
                        &sw_cmds,
                    ));

                    let mut gl_px = vec![0u8; (w * h * 4) as usize];
                    let mut sw_px = vec![0u8; (w * h * 4) as usize];
                    assert!(ogl.backend.read_target_pixels(&mut gl_tgt, w, h, &mut gl_px));
                    assert!(sw.backend.read_target_pixels(&mut sw_tgt, w, h, &mut sw_px));

                    // Verify masked inside-left (20, 20), masked-out right (44, 20), backdrop (2, 2), and white line (32, 60).
                    for &(px, py) in &[(20usize, 20usize), (44, 20), (2, 2), (32, 60)] {
                        let off = (py * (w as usize) + px) * 4;
                        for c in 0..4 {
                            let diff = (gl_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                            assert!(
                                diff <= 3,
                                "frame {frame} pixel ({px},{py}) ch {c} mismatch: gl={} sw={}",
                                gl_px[off + c],
                                sw_px[off + c]
                            );
                        }
                    }
                }
            }

            assert_eq!((ogl.backend.gl.glGetError)(), GL_NO_ERROR);
            ogl.backend.destroy_target(gl_tgt);
            sw.backend.destroy_target(sw_tgt);
        }
    }

    #[test]
    fn opengl_msaa_composite_layer_non_64_aligned_and_shrunk_viewport_parity() {
        let _turn = DriverTurn::take();
        unsafe {
            let Some(ctx) = WglCore33Context::create() else {
                return;
            };
            let backend = OpenGlBackend::new(
                Some(WglCore33Context::proc_loader),
                ctx.opengl32,
                false,
            )
            .expect("OpenGlBackend::new must succeed");
            let mut ogl = GpuEngine::new(backend);
            let mut sw = GpuEngine::new(SoftwareBackend::new());

            let mut red = vec![0u8; 8 * 8 * 4];
            let mut blue = vec![0u8; 8 * 8 * 4];
            for i in 0..(8 * 8) {
                red[i * 4..i * 4 + 4].copy_from_slice(&[200, 50, 70, 255]);
                blue[i * 4..i * 4 + 4].copy_from_slice(&[50, 140, 230, 255]);
            }
            let gl_red = ogl
                .upload_texture(Some(&red), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
                .unwrap();
            let gl_blue = ogl
                .upload_texture(Some(&blue), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
                .unwrap();
            let sw_red = sw
                .upload_texture(Some(&red), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
                .unwrap();
            let sw_blue = sw
                .upload_texture(Some(&blue), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
                .unwrap();

            let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
            let idx = [0u32, 2, 1, 1, 2, 3];
            let pos = [-10.0f32, -10.0, 220.0, -10.0, -10.0, 220.0, 220.0, 220.0];
            assert!(ogl.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));

            let mut gl_large = ogl.backend.create_target().unwrap();
            let mut gl_small = ogl.backend.create_target().unwrap();
            let mut sw_small = sw.backend.create_target().unwrap();

            let _ = ogl.backend.ensure_target(&mut gl_large, 190, 150, 4, 1).unwrap();
            let mut cmds = Vec::new();
            push_leaf(&mut cmds, 1, gl_red, 0, 0, 1.0, &[]);
            cmds.push(CMD_BEGIN_GROUP);
            cmds.push(10); // Screen blend
            cmds.push(0);
            cmds.push(0);
            cmds.push(0.75f32.to_bits());
            cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
            cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
            cmds.push(0);
            push_leaf(&mut cmds, 1, gl_blue, 0, 0, 1.0, &[]);
            cmds.push(CMD_END_GROUP);
            assert!(ogl.draw_canvas_scene(&mut gl_large, 1, 190, 150, [1.0, 0.0, 1.0, 0.0], &cmds));

            let info = ogl.backend.ensure_target(&mut gl_small, 113, 97, 4, 1).unwrap();
            let _ = sw.backend.ensure_target(&mut sw_small, 113, 97, 0, info.effective_scale);
            for _ in 0..8 {
                assert!(ogl.draw_canvas_scene(
                    &mut gl_small,
                    info.effective_scale,
                    113,
                    97,
                    [1.0, 0.0, 1.0, 0.0],
                    &cmds,
                ));
            }

            let mut sw_cmds = Vec::new();
            push_leaf(&mut sw_cmds, 1, sw_red, 0, 0, 1.0, &[]);
            sw_cmds.push(CMD_BEGIN_GROUP);
            sw_cmds.push(10);
            sw_cmds.push(0);
            sw_cmds.push(0);
            sw_cmds.push(0.75f32.to_bits());
            sw_cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
            sw_cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
            sw_cmds.push(0);
            push_leaf(&mut sw_cmds, 1, sw_blue, 0, 0, 1.0, &[]);
            sw_cmds.push(CMD_END_GROUP);
            assert!(sw.draw_canvas_scene(&mut sw_small, 1, 113, 97, [1.0, 0.0, 1.0, 0.0], &sw_cmds));

            let mut gl_px = vec![0u8; 113 * 97 * 4];
            let mut sw_px = vec![0u8; 113 * 97 * 4];
            assert!(ogl.backend.read_target_pixels(&mut gl_small, 113, 97, &mut gl_px));
            assert!(sw.backend.read_target_pixels(&mut sw_small, 113, 97, &mut sw_px));
            let off = (48 * 113 + 56) * 4;
            for c in 0..4 {
                let diff = (gl_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                assert!(
                    diff <= 3,
                    "MSAA CompositeLayer pixel mismatch ch {c}: gl={} sw={}",
                    gl_px[off + c],
                    sw_px[off + c]
                );
            }

            assert_eq!((ogl.backend.gl.glGetError)(), GL_NO_ERROR);
            ogl.backend.destroy_target(gl_large);
            ogl.backend.destroy_target(gl_small);
            sw.backend.destroy_target(sw_small);
        }
    }

    #[test]
    fn opengl_culling_stencils_blends_points_and_host_state_preservation() {
        let _turn = DriverTurn::take();
        unsafe {
            let Some(ctx) = WglCore33Context::create() else {
                return;
            };
            let backend = OpenGlBackend::new(
                Some(WglCore33Context::proc_loader),
                ctx.opengl32,
                false,
            )
            .expect("OpenGlBackend::new must succeed");
            let mut ogl = GpuEngine::new(backend);
            let mut sw = GpuEngine::new(SoftwareBackend::new());

            // Sentinel host GL state to verify save/restore preserves everything,
            // including PBOs, renderbuffer binding, rasterizer discard, sRGB, logic op,
            // sample coverage, and wireframe polygon mode.
            let gl = ogl.backend.gl;
            let mut host_pbos = [0u32; 2];
            (gl.glGenBuffers)(2, host_pbos.as_mut_ptr());
            let [host_unpack_pbo, host_pack_pbo] = host_pbos;
            let pbo_stub = [0u8; 4];
            (gl.glBindBuffer)(GL_PIXEL_UNPACK_BUFFER, host_unpack_pbo);
            (gl.glBufferData)(
                GL_PIXEL_UNPACK_BUFFER,
                4,
                pbo_stub.as_ptr() as *const c_void,
                GL_DYNAMIC_DRAW,
            );
            (gl.glBindBuffer)(GL_PIXEL_PACK_BUFFER, host_pack_pbo);
            (gl.glBufferData)(
                GL_PIXEL_PACK_BUFFER,
                4,
                pbo_stub.as_ptr() as *const c_void,
                GL_DYNAMIC_DRAW,
            );
            let mut host_rbo: GLuint = 0;
            (gl.glGenRenderbuffers)(1, &mut host_rbo);
            (gl.glBindRenderbuffer)(GL_RENDERBUFFER, host_rbo);

            (gl.glViewport)(7, 11, 123, 89);
            (gl.glScissor)(3, 5, 41, 37);
            (gl.glEnable)(GL_SCISSOR_TEST);
            (gl.glEnable)(GL_CULL_FACE);
            (gl.glCullFace)(GL_FRONT);
            (gl.glFrontFace)(GL_CCW);
            (gl.glClearColor)(0.25, 0.5, 0.75, 1.0);
            (gl.glClearStencil)(42);
            (gl.glEnable)(GL_RASTERIZER_DISCARD);
            (gl.glEnable)(GL_FRAMEBUFFER_SRGB);
            (gl.glEnable)(GL_SAMPLE_ALPHA_TO_COVERAGE);
            (gl.glEnable)(GL_SAMPLE_COVERAGE);
            (gl.glEnable)(GL_COLOR_LOGIC_OP);
            if let Some(gl_polygon_mode) = gl.glPolygonMode {
                gl_polygon_mode(GL_FRONT_AND_BACK, GL_LINE);
            }

            let red_px = [255u8, 0, 0, 255].repeat(16);
            let green_px = [0u8, 255, 0, 255].repeat(16);
            let mask_px = [255u8, 255, 255, 255].repeat(16);

            let gl_red = ogl
                .upload_texture(Some(&red_px), 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST)
                .unwrap();
            let gl_green = ogl
                .upload_texture(Some(&green_px), 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST)
                .unwrap();
            let gl_mask = ogl
                .upload_texture(Some(&mask_px), 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST)
                .unwrap();
            let sw_red = sw
                .upload_texture(Some(&red_px), 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST)
                .unwrap();
            let sw_green = sw
                .upload_texture(Some(&green_px), 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST)
                .unwrap();
            let sw_mask = sw
                .upload_texture(Some(&mask_px), 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST)
                .unwrap();

            // Mesh 1: CCW in y-down (0,0)->(0,32)->(32,0) (area < 0, FRONT, kept by BackCcwFront)
            // Mesh 2: CW  in y-down (32,0)->(64,0)->(32,32) (area > 0, BACK, culled by BackCcwFront)
            let ccw_pos = [0.0f32, 0.0, 0.0, 32.0, 32.0, 0.0];
            let cw_pos = [32.0f32, 0.0, 64.0, 0.0, 32.0, 32.0];
            let tri_uv = [0.0f32, 0.0, 0.0, 1.0, 1.0, 0.0];
            let tri_idx = [0u32, 1, 2];
            assert!(ogl.sync_mesh(1, Some(&ccw_pos), Some(&tri_uv), Some(&tri_idx)));
            assert!(ogl.sync_mesh(2, Some(&cw_pos), Some(&tri_uv), Some(&tri_idx)));
            assert!(sw.sync_mesh(1, Some(&ccw_pos), Some(&tri_uv), Some(&tri_idx)));
            assert!(sw.sync_mesh(2, Some(&cw_pos), Some(&tri_uv), Some(&tri_idx)));

            let mut gl_tgt = ogl.backend.create_target().unwrap();
            let mut sw_tgt = sw.backend.create_target().unwrap();
            let _ = ogl.backend.ensure_target(&mut gl_tgt, 64, 64, 0, 1).unwrap();
            let _ = sw.backend.ensure_target(&mut sw_tgt, 64, 64, 0, 1).unwrap();

            let build_cmds = |t_red: u32, t_green: u32, t_mask: u32| -> Vec<u32> {
                let mut cmds = Vec::new();
                // Backface-culled CCW (kept) and CW (culled) triangles.
                push_leaf(&mut cmds, 1, t_red, 0, LEAF_FLAG_CULL_BACKFACES, 1.0, &[]);
                push_leaf(&mut cmds, 2, t_green, 0, LEAF_FLAG_CULL_BACKFACES, 1.0, &[]);
                // Inverted mask over mesh 1: should NOT paint over mesh 1 (mask == 1 => 1-m == 0)
                push_leaf(
                    &mut cmds,
                    1,
                    t_green,
                    0,
                    LEAF_FLAG_INVERT_MASK,
                    1.0,
                    &[(1, t_mask)],
                );
                // Even-odd FillBatch in bottom-left (4..28 x 36..60) with hole (10..22 x 42..54)
                cmds.extend_from_slice(&[CMD_FILL_BATCH, 0xFF_00_80_FF, 2]);
                cmds.push(4);
                for &v in &[4.0f32, 36.0, 28.0, 36.0, 28.0, 60.0, 4.0, 60.0] {
                    cmds.push(v.to_bits());
                }
                cmds.push(4);
                for &v in &[10.0f32, 42.0, 22.0, 42.0, 22.0, 54.0, 10.0, 54.0] {
                    cmds.push(v.to_bits());
                }
                // Clipped TextureQuad inside the hole (12..18 x 44..50)
                cmds.extend_from_slice(&[CMD_TEXTURE_QUAD, t_green, QUAD_FLAG_NEAREST_MAG]);
                cmds.push(1.0f32.to_bits());
                for &v in &[0.0f32, 32.0, 32.0, 32.0, 0.0, 64.0, 32.0, 64.0] {
                    cmds.push(v.to_bits());
                }
                for &v in &[0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0] {
                    cmds.push(v.to_bits());
                }
                cmds.push(1);
                for &v in &[12.0f32, 44.0, 18.0, 50.0] {
                    cmds.push(v.to_bits());
                }
                // Translucent once-stroked polyline + ringed point in bottom-right
                cmds.extend_from_slice(&[CMD_POLYLINE_BATCH, 0x80_FF_FF_00]);
                cmds.push(4.0f32.to_bits());
                cmds.push(1);
                cmds.push(3);
                for &v in &[36.0f32, 48.0, 48.0, 48.0, 60.0, 48.0] {
                    cmds.push(v.to_bits());
                }
                cmds.extend_from_slice(&[CMD_POINT_BATCH, 0xFF_FF_00_FF, 0xFF_FF_FF_FF]);
                cmds.push(5.0f32.to_bits());
                cmds.push(2.0f32.to_bits());
                cmds.push(1);
                cmds.push(50.0f32.to_bits());
                cmds.push(20.0f32.to_bits());
                cmds
            };

            let gl_cmds = build_cmds(gl_red, gl_green, gl_mask);
            let sw_cmds = build_cmds(sw_red, sw_green, sw_mask);
            assert!(ogl.draw_canvas_scene(&mut gl_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &gl_cmds));
            assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &sw_cmds));

            // Verify host GL state is 100% preserved after `upload_texture`, `ensure_target`,
            // and `execute_frame`!
            let mut vp = [0i32; 4];
            (gl.glGetIntegerv)(GL_VIEWPORT, vp.as_mut_ptr());
            assert_eq!(vp, [7, 11, 123, 89], "viewport corrupted");
            let mut sc = [0i32; 4];
            (gl.glGetIntegerv)(GL_SCISSOR_BOX, sc.as_mut_ptr());
            assert_eq!(sc, [3, 5, 41, 37], "scissor box corrupted");
            assert_ne!((gl.glIsEnabled)(GL_SCISSOR_TEST), 0);
            assert_ne!((gl.glIsEnabled)(GL_CULL_FACE), 0);
            assert_eq!(gl.get_int(GL_CULL_FACE_MODE), GL_FRONT as i32);
            assert_eq!(gl.get_int(GL_FRONT_FACE), GL_CCW as i32);
            assert_eq!(gl.get_int(GL_STENCIL_CLEAR_VALUE), 42);
            assert_eq!(
                gl.get_int(GL_PIXEL_UNPACK_BUFFER_BINDING),
                host_unpack_pbo as i32,
                "GL_PIXEL_UNPACK_BUFFER binding corrupted"
            );
            assert_eq!(
                gl.get_int(GL_PIXEL_PACK_BUFFER_BINDING),
                host_pack_pbo as i32,
                "GL_PIXEL_PACK_BUFFER binding corrupted"
            );
            assert_eq!(
                gl.get_int(GL_RENDERBUFFER_BINDING),
                host_rbo as i32,
                "GL_RENDERBUFFER_BINDING corrupted"
            );
            assert_ne!(
                (gl.glIsEnabled)(GL_RASTERIZER_DISCARD),
                0,
                "GL_RASTERIZER_DISCARD not restored"
            );
            assert_ne!(
                (gl.glIsEnabled)(GL_FRAMEBUFFER_SRGB),
                0,
                "GL_FRAMEBUFFER_SRGB not restored"
            );
            assert_ne!(
                (gl.glIsEnabled)(GL_SAMPLE_ALPHA_TO_COVERAGE),
                0,
                "GL_SAMPLE_ALPHA_TO_COVERAGE not restored"
            );
            assert_ne!(
                (gl.glIsEnabled)(GL_SAMPLE_COVERAGE),
                0,
                "GL_SAMPLE_COVERAGE not restored"
            );
            assert_ne!(
                (gl.glIsEnabled)(GL_COLOR_LOGIC_OP),
                0,
                "GL_COLOR_LOGIC_OP not restored"
            );
            if gl.glPolygonMode.is_some() {
                let mut pm = [0i32; 2];
                (gl.glGetIntegerv)(GL_POLYGON_MODE, pm.as_mut_ptr());
                assert_eq!(pm[0], GL_LINE as i32, "GL_POLYGON_MODE not restored");
            }
            assert_eq!((gl.glGetError)(), GL_NO_ERROR);

            let mut gl_px = vec![0u8; 64 * 64 * 4];
            let mut sw_px = vec![0u8; 64 * 64 * 4];
            assert!(ogl.backend.read_target_pixels(&mut gl_tgt, 64, 64, &mut gl_px));
            assert!(sw.backend.read_target_pixels(&mut sw_tgt, 64, 64, &mut sw_px));

            // Verify PBO bindings remain intact after `read_target_pixels` as well!
            assert_eq!(
                gl.get_int(GL_PIXEL_PACK_BUFFER_BINDING),
                host_pack_pbo as i32,
                "GL_PIXEL_PACK_BUFFER corrupted by read_target_pixels"
            );
            assert_eq!(
                gl.get_int(GL_PIXEL_UNPACK_BUFFER_BINDING),
                host_unpack_pbo as i32,
                "GL_PIXEL_UNPACK_BUFFER corrupted by read_target_pixels"
            );
            assert_eq!((gl.glGetError)(), GL_NO_ERROR);

            // Sample key points across all features:
            // (8,8): kept CCW red triangle (inverted mask kept it red)
            // (40,8): culled CW green triangle (transparent)
            // (6,40): FillBatch outer ring (opaque blue-cyan)
            // (20,52): FillBatch inner hole outside clip (transparent)
            // (15,47): clipped TextureQuad inside hole (green)
            // (48,48): once-stroked polyline joint (no double-blend!)
            // (50,20): ringed point center (magenta) & (54,20): ring stroke (white)
            for &(px, py) in &[
                (8usize, 8usize),
                (40, 8),
                (6, 40),
                (20, 52),
                (15, 47),
                (48, 48),
                (50, 20),
                (54, 20),
            ] {
                let off = (py * 64 + px) * 4;
                for c in 0..4 {
                    let diff = (gl_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                    assert!(
                        diff <= 3,
                        "feature pixel ({px},{py}) ch {c} mismatch: gl={:?} sw={:?}",
                        &gl_px[off..off + 4],
                        &sw_px[off..off + 4]
                    );
                }
            }

            (gl.glBindBuffer)(GL_PIXEL_UNPACK_BUFFER, 0);
            (gl.glBindBuffer)(GL_PIXEL_PACK_BUFFER, 0);
            (gl.glBindRenderbuffer)(GL_RENDERBUFFER, 0);
            (gl.glDeleteBuffers)(2, host_pbos.as_ptr());
            (gl.glDeleteRenderbuffers)(1, &host_rbo);

            ogl.backend.destroy_target(gl_tgt);
            sw.backend.destroy_target(sw_tgt);
        }
    }

    #[test]
    fn opengl_edge_cases_mesh_uv_mask_composite_and_validation() {
        let _turn = DriverTurn::take();
        unsafe {
            let Some(ctx) = WglCore33Context::create() else {
                return;
            };
            let mut backend = OpenGlBackend::new(
                Some(WglCore33Context::proc_loader),
                ctx.opengl32,
                false,
            )
            .expect("OpenGlBackend::new must succeed");

            // Oversized and truncated texture uploads must be rejected cleanly with zero GL errors.
            let dummy_buf = [255u8; 16];
            let oversized = [MipLevel {
                width: backend.max_texture_size + 1,
                height: 1,
                bgra_premul: &dummy_buf,
            }];
            assert!(backend.upload_texture(&oversized, FILTER_NEAREST).is_none());
            let truncated = [MipLevel {
                width: 4,
                height: 4,
                bgra_premul: &dummy_buf,
            }];
            assert!(backend.upload_texture(&truncated, FILTER_NEAREST).is_none());

            let green_bgra = [0u8, 255, 0, 255].repeat(16);
            let tex_id = backend
                .upload_texture(
                    &[MipLevel {
                        width: 4,
                        height: 4,
                        bgra_premul: &green_bgra,
                    }],
                    FILTER_NEAREST,
                )
                .expect("valid 4x4 texture must upload");

            let mut tgt = backend.create_target().unwrap();
            let info = backend.ensure_target(&mut tgt, 32, 32, 0, 1).unwrap();
            assert_eq!(info.native_format, GL_RGBA8 as i32);

            let scratch = FrameScratch::default();
            // Invalid execute_frame dimensions must return false.
            assert!(!backend.execute_frame(&mut tgt, 0, 32, &scratch, &[]));
            assert!(!backend.execute_frame(&mut tgt, 32, 0, &scratch, &[]));
            assert!(!backend.execute_frame(
                &mut tgt,
                info.capacity_width + 1,
                32,
                &scratch,
                &[]
            ));
            assert!(!backend.execute_frame(
                &mut tgt,
                32,
                info.capacity_height + 1,
                &scratch,
                &[]
            ));

            // Position-only mesh (uv_count == 0): SolidColor draws, Textured skips cleanly,
            // and mask_offscreen == None skips Normal and downgrades Inverted to unmasked.
            let pos = [0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0];
            let idx = [0u32, 2, 1, 1, 2, 3];
            assert!(backend.sync_mesh(10, Some(&pos), None, Some(&idx)));
            // Empty positions mesh (pos_count == 0): must skip cleanly.
            assert!(backend.sync_mesh(11, Some(&[]), None, Some(&idx)));

            let ops = [
                LowOp::BeginPass {
                    pass: PassTarget::Root,
                    clear_color: Some([0, 0, 32, 32]),
                    clear_stencil: true,
                },
                // Should be skipped (pos_count == 0)
                LowOp::DrawTriangles {
                    source: TriSource::CachedMesh(11),
                    transform: [1.0, 0.0, 1.0, 0.0],
                    texture_id: 0,
                    shader: MeshShaderMode::SolidColor([1.0, 1.0, 1.0, 1.0]),
                    blend: HwBlend::SourceOver,
                    multiply: [1.0, 1.0, 1.0],
                    screen: [0.0, 0.0, 0.0],
                    opacity: 1.0,
                    mask: MaskSampling::None,
                    cull: CullMode::None,
                    nearest_mag: false,
                    stencil: StencilMode::Disabled,
                    color_write: true,
                    scissor: [0, 0, 32, 32],
                },
                // Should be skipped (uv_count == 0 for Textured)
                LowOp::DrawTriangles {
                    source: TriSource::CachedMesh(10),
                    transform: [1.0, 0.0, 1.0, 0.0],
                    texture_id: tex_id,
                    shader: MeshShaderMode::Textured,
                    blend: HwBlend::SourceOver,
                    multiply: [1.0, 1.0, 1.0],
                    screen: [0.0, 0.0, 0.0],
                    opacity: 1.0,
                    mask: MaskSampling::None,
                    cull: CullMode::None,
                    nearest_mag: false,
                    stencil: StencilMode::Disabled,
                    color_write: true,
                    scissor: [0, 0, 32, 32],
                },
                // SolidColor on position-only mesh with Inverted mask & no mask_offscreen -> draws blue!
                LowOp::DrawTriangles {
                    source: TriSource::CachedMesh(10),
                    transform: [1.0, 0.0, 1.0, 0.0],
                    texture_id: 0,
                    shader: MeshShaderMode::SolidColor([0.0, 0.0, 1.0, 1.0]),
                    blend: HwBlend::SourceOver,
                    multiply: [1.0, 1.0, 1.0],
                    screen: [0.0, 0.0, 0.0],
                    opacity: 1.0,
                    mask: MaskSampling::Inverted,
                    cull: CullMode::None,
                    nearest_mag: false,
                    stencil: StencilMode::Disabled,
                    color_write: true,
                    scissor: [0, 0, 32, 32],
                },
                // Normal mask with no mask_offscreen -> skipped (must not overwrite blue with red)!
                LowOp::DrawTriangles {
                    source: TriSource::CachedMesh(10),
                    transform: [1.0, 0.0, 1.0, 0.0],
                    texture_id: 0,
                    shader: MeshShaderMode::SolidColor([1.0, 0.0, 0.0, 1.0]),
                    blend: HwBlend::SourceOver,
                    multiply: [1.0, 1.0, 1.0],
                    screen: [0.0, 0.0, 0.0],
                    opacity: 1.0,
                    mask: MaskSampling::Normal,
                    cull: CullMode::None,
                    nearest_mag: false,
                    stencil: StencilMode::Disabled,
                    color_write: true,
                    scissor: [0, 0, 32, 32],
                },
                // Self-feedback and out-of-bounds CompositeLayer must be skipped safely.
                LowOp::BeginPass {
                    pass: PassTarget::Layer(0),
                    clear_color: Some([0, 0, 32, 32]),
                    clear_stencil: false,
                },
                LowOp::CompositeLayer {
                    src_depth: 0,
                    dst: PassTarget::Layer(0),
                    scissor: [0, 0, 32, 32],
                    color_mode: 0,
                    alpha_mode: 0,
                    opacity: 1.0,
                    multiply: [1.0, 1.0, 1.0],
                    screen: [0.0, 0.0, 0.0],
                    mask: MaskSampling::None,
                },
                LowOp::CompositeLayer {
                    src_depth: 0,
                    dst: PassTarget::Layer(99),
                    scissor: [0, 0, 32, 32],
                    color_mode: 0,
                    alpha_mode: 0,
                    opacity: 1.0,
                    multiply: [1.0, 1.0, 1.0],
                    screen: [0.0, 0.0, 0.0],
                    mask: MaskSampling::None,
                },
            ];
            assert!(backend.execute_frame(&mut tgt, 32, 32, &scratch, &ops));
            let mut px = vec![0u8; 32 * 32 * 4];
            assert!(backend.read_target_pixels(&mut tgt, 32, 32, &mut px));
            let off = (16 * 32 + 16) * 4;
            assert_eq!(&px[off..off + 4], &[0, 0, 255, 255]);

            // Now upload UVs to mesh 10 and verify Textured draw succeeds (re-enables attrib 1).
            let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
            assert!(backend.sync_mesh(10, None, Some(&uvs), None));
            let tex_ops = [
                LowOp::BeginPass {
                    pass: PassTarget::Root,
                    clear_color: Some([0, 0, 32, 32]),
                    clear_stencil: false,
                },
                LowOp::DrawTriangles {
                    source: TriSource::CachedMesh(10),
                    transform: [1.0, 0.0, 1.0, 0.0],
                    texture_id: tex_id,
                    shader: MeshShaderMode::Textured,
                    blend: HwBlend::SourceOver,
                    multiply: [1.0, 1.0, 1.0],
                    screen: [0.0, 0.0, 0.0],
                    opacity: 1.0,
                    mask: MaskSampling::Inverted, // no mask_offscreen -> downgraded to None
                    cull: CullMode::None,
                    nearest_mag: true,
                    stencil: StencilMode::Disabled,
                    color_write: true,
                    scissor: [0, 0, 32, 32],
                },
            ];
            assert!(backend.execute_frame(&mut tgt, 32, 32, &scratch, &tex_ops));
            assert!(backend.read_target_pixels(&mut tgt, 32, 32, &mut px));
            assert_eq!(&px[off..off + 4], &[0, 255, 0, 255]);

            assert_eq!((backend.gl.glGetError)(), GL_NO_ERROR);
            backend.destroy_target(tgt);
        }
    }

    #[test]
    fn opengl_cubism_blends_w3c_composite_modes_and_dynamic_surface_parity() {
        let _turn = DriverTurn::take();
        unsafe {
            let Some(ctx) = WglCore33Context::create() else {
                return;
            };
            let backend = OpenGlBackend::new(
                Some(WglCore33Context::proc_loader),
                ctx.opengl32,
                false,
            )
            .expect("OpenGlBackend::new must succeed");
            let mut ogl = GpuEngine::new(backend);
            let mut sw = GpuEngine::new(SoftwareBackend::new());

            // Base texture (semi-transparent warm orange) and overlay texture (semi-transparent teal)
            let base_px = [200u8, 120, 40, 200].repeat(16);
            let over_px = [60u8, 180, 210, 160].repeat(16);
            let gl_base = ogl
                .upload_texture(Some(&base_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
                .unwrap();
            let gl_over = ogl
                .upload_texture(Some(&over_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
                .unwrap();
            let sw_base = sw
                .upload_texture(Some(&base_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
                .unwrap();
            let sw_over = sw
                .upload_texture(Some(&over_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
                .unwrap();

            // 4x4 gradient surface texture for DynamicSurface homography + flip_y check
            let mut surf_px = vec![0u8; 4 * 4 * 4];
            for y in 0..4usize {
                for x in 0..4usize {
                    let off = (y * 4 + x) * 4;
                    surf_px[off] = (x * 80) as u8;
                    surf_px[off + 1] = (y * 80) as u8;
                    surf_px[off + 2] = 200;
                    surf_px[off + 3] = 255;
                }
            }
            let gl_surf = ogl
                .upload_texture(Some(&surf_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
                .unwrap();
            let sw_surf = sw
                .upload_texture(Some(&surf_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
                .unwrap();

            let pos = [0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0];
            let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
            let idx = [0u32, 2, 1, 1, 2, 3];
            assert!(ogl.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));

            let mut gl_tgt = ogl.backend.create_target().unwrap();
            let mut sw_tgt = sw.backend.create_target().unwrap();
            let _ = ogl.backend.ensure_target(&mut gl_tgt, 32, 32, 0, 1).unwrap();
            let _ = sw.backend.ensure_target(&mut sw_tgt, 32, 32, 0, 1).unwrap();

            // Verify Cubism Add (1), Cubism Multiply (2), and W3C/Porter-Duff combinations
            let modes: &[(u32, u32)] = &[
                (1, 0),  // CubismAdd
                (2, 0),  // CubismMultiply
                (11, 0), // ColorDodge + Over
                (14, 1), // HardLight + SrcAtop
                (16, 3), // Color + ConjointOver
                (17, 4), // Luminosity + DisjointOver
                (0, 2),  // Normal + DstOut
            ];
            for &(cm, am) in modes {
                let make_cmds = |t_base: u32, t_over: u32| -> Vec<u32> {
                    let mut cmds = Vec::new();
                    push_leaf(&mut cmds, 1, t_base, 0, 0, 1.0, &[]);
                    cmds.push(CMD_BEGIN_GROUP);
                    cmds.push(cm);
                    cmds.push(am);
                    cmds.push(0);
                    cmds.push(0.9f32.to_bits());
                    cmds.extend_from_slice(&[0.9f32.to_bits(), 1.0f32.to_bits(), 0.8f32.to_bits()]);
                    cmds.extend_from_slice(&[0.05f32.to_bits(), 0.1f32.to_bits(), 0.0f32.to_bits()]);
                    cmds.push(0);
                    push_leaf(&mut cmds, 1, t_over, 0, 0, 1.0, &[]);
                    cmds.push(CMD_END_GROUP);
                    cmds
                };
                let gl_cmds = make_cmds(gl_base, gl_over);
                let sw_cmds = make_cmds(sw_base, sw_over);
                assert!(ogl.draw_canvas_scene(&mut gl_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &gl_cmds));
                assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &sw_cmds));

                let mut gl_px = vec![0u8; 32 * 32 * 4];
                let mut sw_px = vec![0u8; 32 * 32 * 4];
                assert!(ogl.backend.read_target_pixels(&mut gl_tgt, 32, 32, &mut gl_px));
                assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));
                let off = (16 * 32 + 16) * 4;
                for c in 0..4 {
                    let diff = (gl_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                    assert!(
                        diff <= 3,
                        "blend ({cm},{am}) ch {c} mismatch: gl={:?} sw={:?}",
                        &gl_px[off..off + 4],
                        &sw_px[off..off + 4]
                    );
                }
            }

            // Direct LowOp test for DynamicSurface with homography + flip_y = true
            let scratch = FrameScratch::default();
            let homog = [1.0 / 32.0, 0.0, 0.0, 0.0, 1.0 / 32.0, 0.0, 0.0, 0.0, 1.0];
            let gl_ops = [
                LowOp::BeginPass {
                    pass: PassTarget::Root,
                    clear_color: Some([0, 0, 32, 32]),
                    clear_stencil: true,
                },
                LowOp::DrawTriangles {
                    source: TriSource::CachedMesh(1),
                    transform: [1.0, 0.0, 1.0, 0.0],
                    texture_id: gl_base,
                    shader: MeshShaderMode::DynamicSurface {
                        surface_tex: gl_surf as u64,
                        homography_inv: homog,
                        flip_y: true,
                    },
                    blend: HwBlend::SourceOver,
                    multiply: [1.0, 1.0, 1.0],
                    screen: [0.0, 0.0, 0.0],
                    opacity: 1.0,
                    mask: MaskSampling::None,
                    cull: CullMode::None,
                    nearest_mag: false,
                    stencil: StencilMode::Disabled,
                    color_write: true,
                    scissor: [0, 0, 32, 32],
                },
            ];
            let sw_ops = [
                gl_ops[0],
                LowOp::DrawTriangles {
                    source: TriSource::CachedMesh(1),
                    transform: [1.0, 0.0, 1.0, 0.0],
                    texture_id: sw_base,
                    shader: MeshShaderMode::DynamicSurface {
                        surface_tex: sw_surf as u64,
                        homography_inv: homog,
                        flip_y: true,
                    },
                    blend: HwBlend::SourceOver,
                    multiply: [1.0, 1.0, 1.0],
                    screen: [0.0, 0.0, 0.0],
                    opacity: 1.0,
                    mask: MaskSampling::None,
                    cull: CullMode::None,
                    nearest_mag: false,
                    stencil: StencilMode::Disabled,
                    color_write: true,
                    scissor: [0, 0, 32, 32],
                },
            ];
            assert!(ogl.backend.execute_frame(&mut gl_tgt, 32, 32, &scratch, &gl_ops));
            assert!(sw.backend.execute_frame(&mut sw_tgt, 32, 32, &scratch, &sw_ops));
            let mut gl_px = vec![0u8; 32 * 32 * 4];
            let mut sw_px = vec![0u8; 32 * 32 * 4];
            assert!(ogl.backend.read_target_pixels(&mut gl_tgt, 32, 32, &mut gl_px));
            assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));
            for &(px, py) in &[(4usize, 4usize), (28, 4), (4, 28), (28, 28)] {
                let off = (py * 32 + px) * 4;
                for c in 0..4 {
                    let diff = (gl_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                    assert!(
                        diff <= 4,
                        "DynamicSurface ({px},{py}) ch {c} mismatch: gl={:?} sw={:?}",
                        &gl_px[off..off + 4],
                        &sw_px[off..off + 4]
                    );
                }
            }

            assert_eq!((ogl.backend.gl.glGetError)(), GL_NO_ERROR);
            ogl.backend.destroy_target(gl_tgt);
            sw.backend.destroy_target(sw_tgt);
        }
    }

    #[cfg(target_os = "windows")]
    #[test]
    fn opengl_current_context_auto_loader_and_target_fbo() {
        let _turn = DriverTurn::take();
        let Some(_ctx) = (unsafe { WglCore33Context::create() }) else {
            return;
        };
        let mut dev = crate::gpu::GpuDevice::new_opengl_current(false)
            .expect("GpuDevice::new_opengl_current must succeed on an active WGL Core 3.3 context");
        assert_eq!(dev.backend_kind(), crate::gpu::BACKEND_OPENGL);
        let mut tgt = dev.create_target().expect("create_target");
        assert_eq!(crate::gpu::GpuDevice::target_gl_framebuffer(&tgt), 0);
        let info = dev.ensure_target(&mut tgt, 32, 24, 0, 1).expect("ensure_target");
        assert_ne!(info.native_texture, 0);
        assert_ne!(crate::gpu::GpuDevice::target_gl_framebuffer(&tgt), 0);
        dev.destroy_target(tgt);
    }

    #[test]
    fn opengl_msaa2_and_msaa4_enable_multisample_despite_disabled_host_state() {
        let _turn = DriverTurn::take();
        unsafe {
            let Some(ctx) = WglCore33Context::create() else {
                return;
            };
            let mut backend = OpenGlBackend::new(
                Some(WglCore33Context::proc_loader),
                ctx.opengl32,
                false,
            )
            .expect("OpenGlBackend::new must succeed");
            let gl = backend.gl;

            // Slanted white triangle crossing pixel centers diagonally so MSAA must produce
            // intermediate fractional coverage alpha values (0 < a < 255) along the diagonal edge.
            let pos = [2.0f32, 2.0, 29.0, 7.0, 6.0, 29.0];
            let idx = [0u32, 1, 2];
            assert!(backend.sync_mesh(1, Some(&pos), None, Some(&idx)));

            let mut tgt = backend.create_target().unwrap();
            let scratch = FrameScratch::default();
            let ops = [
                LowOp::BeginPass {
                    pass: PassTarget::Root,
                    clear_color: Some([0, 0, 32, 32]),
                    clear_stencil: true,
                },
                LowOp::DrawTriangles {
                    source: TriSource::CachedMesh(1),
                    transform: [1.0, 0.0, 1.0, 0.0],
                    texture_id: 0,
                    shader: MeshShaderMode::SolidColor([1.0, 1.0, 1.0, 1.0]),
                    blend: HwBlend::SourceOver,
                    multiply: [1.0, 1.0, 1.0],
                    screen: [0.0, 0.0, 0.0],
                    opacity: 1.0,
                    mask: MaskSampling::None,
                    cull: CullMode::None,
                    nearest_mag: false,
                    stencil: StencilMode::Disabled,
                    color_write: true,
                    scissor: [0, 0, 32, 32],
                },
            ];

            for &req_samples in &[2u32, 4u32] {
                let info = backend
                    .ensure_target(&mut tgt, 32, 32, req_samples, 1)
                    .expect("ensure_target must succeed for MSAA");
                if backend.max_samples >= req_samples {
                    assert_eq!(
                        info.effective_samples, req_samples,
                        "OpenGlBackend must preserve requested MSAA_{req_samples}"
                    );
                }

                // Simulate Skia leaving GL_MULTISAMPLE disabled before p2l_gpu renders.
                (gl.glDisable)(GL_MULTISAMPLE);
                assert_eq!((gl.glIsEnabled)(GL_MULTISAMPLE), 0);

                assert!(backend.execute_frame(&mut tgt, 32, 32, &scratch, &ops));

                // Host state must be restored exactly (still disabled).
                assert_eq!(
                    (gl.glIsEnabled)(GL_MULTISAMPLE),
                    0,
                    "FullStateGuard must restore host GL_MULTISAMPLE=disabled"
                );

                if info.effective_samples >= 2 {
                    let mut px = vec![0u8; 32 * 32 * 4];
                    assert!(backend.read_target_pixels(&mut tgt, 32, 32, &mut px));
                    let partial_alpha_count = px
                        .chunks_exact(4)
                        .filter(|p| p[3] > 0 && p[3] < 255)
                        .count();
                    assert!(
                        partial_alpha_count > 0,
                        "MSAA_{} must produce antialiased edge coverage even when host disabled GL_MULTISAMPLE",
                        info.effective_samples
                    );
                }
            }

            // Single-sampled pass with host GL_MULTISAMPLE enabled must restore it enabled.
            let info1 = backend.ensure_target(&mut tgt, 32, 32, 0, 1).unwrap();
            assert_eq!(info1.effective_samples, 1);
            (gl.glEnable)(GL_MULTISAMPLE);
            assert!(backend.execute_frame(&mut tgt, 32, 32, &scratch, &ops));
            assert_ne!(
                (gl.glIsEnabled)(GL_MULTISAMPLE),
                0,
                "FullStateGuard must restore host GL_MULTISAMPLE=enabled"
            );

            assert_eq!((gl.glGetError)(), GL_NO_ERROR);
            backend.destroy_target(tgt);
        }
    }
}
