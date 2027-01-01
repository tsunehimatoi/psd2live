//! OpenGL 3.3 Core and OpenGL ES 3.0 types, constants, and dynamic function loader.

use super::GlGetProcAddress;
use std::ffi::{c_char, c_void, CStr};
use std::mem::transmute;

pub(super) type GLenum = u32;
pub(super) type GLboolean = u8;
pub(super) type GLbitfield = u32;
pub(super) type GLint = i32;
pub(super) type GLuint = u32;
pub(super) type GLsizei = i32;
pub(super) type GLfloat = f32;
pub(super) type GLsizeiptr = isize;

// Core OpenGL 3.3 / OpenGL ES 3.0 constants.
pub(super) const GL_NO_ERROR: GLenum = 0;
pub(super) const GL_ZERO: GLenum = 0;
pub(super) const GL_ONE: GLenum = 1;
pub(super) const GL_TRIANGLES: GLenum = 0x0004;

pub(super) const GL_EQUAL: GLenum = 0x0202;
pub(super) const GL_ALWAYS: GLenum = 0x0207;

pub(super) const GL_ONE_MINUS_SRC_ALPHA: GLenum = 0x0303;
pub(super) const GL_DST_COLOR: GLenum = 0x0306;

pub(super) const GL_FRONT: GLenum = 0x0404;
pub(super) const GL_BACK: GLenum = 0x0405;
pub(super) const GL_FRONT_AND_BACK: GLenum = 0x0408;
pub(super) const GL_CW: GLenum = 0x0900;

pub(super) const GL_POLYGON_MODE: GLenum = 0x0B40;
pub(super) const GL_CULL_FACE: GLenum = 0x0B44;
pub(super) const GL_CULL_FACE_MODE: GLenum = 0x0B45;
pub(super) const GL_FRONT_FACE: GLenum = 0x0B46;
pub(super) const GL_DEPTH_TEST: GLenum = 0x0B71;
pub(super) const GL_DEPTH_WRITEMASK: GLenum = 0x0B72;
pub(super) const GL_STENCIL_TEST: GLenum = 0x0B90;
pub(super) const GL_STENCIL_CLEAR_VALUE: GLenum = 0x0B91;
pub(super) const GL_STENCIL_FUNC: GLenum = 0x0B92;
pub(super) const GL_STENCIL_VALUE_MASK: GLenum = 0x0B93;
pub(super) const GL_STENCIL_FAIL: GLenum = 0x0B94;
pub(super) const GL_STENCIL_PASS_DEPTH_FAIL: GLenum = 0x0B95;
pub(super) const GL_STENCIL_PASS_DEPTH_PASS: GLenum = 0x0B96;
pub(super) const GL_STENCIL_REF: GLenum = 0x0B97;
pub(super) const GL_STENCIL_WRITEMASK: GLenum = 0x0B98;
pub(super) const GL_VIEWPORT: GLenum = 0x0BA2;
pub(super) const GL_BLEND: GLenum = 0x0BE2;
pub(super) const GL_COLOR_LOGIC_OP: GLenum = 0x0BF2;
pub(super) const GL_SCISSOR_BOX: GLenum = 0x0C10;
pub(super) const GL_SCISSOR_TEST: GLenum = 0x0C11;
pub(super) const GL_COLOR_CLEAR_VALUE: GLenum = 0x0C22;
pub(super) const GL_COLOR_WRITEMASK: GLenum = 0x0C23;

pub(super) const GL_UNPACK_ROW_LENGTH: GLenum = 0x0CF2;
pub(super) const GL_UNPACK_SKIP_ROWS: GLenum = 0x0CF3;
pub(super) const GL_UNPACK_SKIP_PIXELS: GLenum = 0x0CF4;
pub(super) const GL_UNPACK_ALIGNMENT: GLenum = 0x0CF5;
pub(super) const GL_PACK_ROW_LENGTH: GLenum = 0x0D02;
pub(super) const GL_PACK_SKIP_ROWS: GLenum = 0x0D03;
pub(super) const GL_PACK_SKIP_PIXELS: GLenum = 0x0D04;
pub(super) const GL_PACK_ALIGNMENT: GLenum = 0x0D05;
pub(super) const GL_MAX_TEXTURE_SIZE: GLenum = 0x0D33;

pub(super) const GL_TEXTURE_2D: GLenum = 0x0DE1;
pub(super) const GL_UNSIGNED_BYTE: GLenum = 0x1401;
pub(super) const GL_UNSIGNED_INT: GLenum = 0x1405;
pub(super) const GL_FLOAT: GLenum = 0x1406;

pub(super) const GL_RGBA: GLenum = 0x1908;
pub(super) const GL_FILL: GLenum = 0x1B02;
pub(super) const GL_KEEP: GLenum = 0x1E00;
pub(super) const GL_REPLACE: GLenum = 0x1E01;

pub(super) const GL_RENDERER: GLenum = 0x1F01;
pub(super) const GL_VERSION: GLenum = 0x1F02;

pub(super) const GL_NEAREST: GLenum = 0x2600;
pub(super) const GL_LINEAR: GLenum = 0x2601;
pub(super) const GL_LINEAR_MIPMAP_LINEAR: GLenum = 0x2703;
pub(super) const GL_TEXTURE_MAG_FILTER: GLenum = 0x2800;
pub(super) const GL_TEXTURE_MIN_FILTER: GLenum = 0x2801;
pub(super) const GL_TEXTURE_WRAP_S: GLenum = 0x2802;
pub(super) const GL_TEXTURE_WRAP_T: GLenum = 0x2803;

pub(super) const GL_COLOR_BUFFER_BIT: GLbitfield = 0x0000_4000;
pub(super) const GL_STENCIL_BUFFER_BIT: GLbitfield = 0x0000_0400;

pub(super) const GL_FUNC_ADD: GLenum = 0x8006;
pub(super) const GL_BLEND_EQUATION_RGB: GLenum = 0x8009;
pub(super) const GL_RGBA8: GLenum = 0x8058;
pub(super) const GL_TEXTURE_BINDING_2D: GLenum = 0x8069;
pub(super) const GL_MULTISAMPLE: GLenum = 0x809D;
pub(super) const GL_SAMPLE_ALPHA_TO_COVERAGE: GLenum = 0x809E;
pub(super) const GL_SAMPLE_COVERAGE: GLenum = 0x80A0;
pub(super) const GL_BLEND_DST_RGB: GLenum = 0x80C8;
pub(super) const GL_BLEND_SRC_RGB: GLenum = 0x80C9;
pub(super) const GL_BLEND_DST_ALPHA: GLenum = 0x80CA;
pub(super) const GL_BLEND_SRC_ALPHA: GLenum = 0x80CB;
pub(super) const GL_CLAMP_TO_EDGE: GLenum = 0x812F;
pub(super) const GL_TEXTURE_BASE_LEVEL: GLenum = 0x813C;
pub(super) const GL_TEXTURE_MAX_LEVEL: GLenum = 0x813D;
pub(super) const GL_DEPTH_STENCIL_ATTACHMENT: GLenum = 0x821A;
pub(super) const GL_TEXTURE0: GLenum = 0x84C0;
pub(super) const GL_ACTIVE_TEXTURE: GLenum = 0x84E0;
pub(super) const GL_TEXTURE_MAX_ANISOTROPY_EXT: GLenum = 0x84FE;
pub(super) const GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT: GLenum = 0x84FF;
pub(super) const GL_VERTEX_ARRAY_BINDING: GLenum = 0x85B5;
pub(super) const GL_STENCIL_BACK_FUNC: GLenum = 0x8800;
pub(super) const GL_STENCIL_BACK_FAIL: GLenum = 0x8801;
pub(super) const GL_STENCIL_BACK_PASS_DEPTH_FAIL: GLenum = 0x8802;
pub(super) const GL_STENCIL_BACK_PASS_DEPTH_PASS: GLenum = 0x8803;
pub(super) const GL_BLEND_EQUATION_ALPHA: GLenum = 0x883D;
pub(super) const GL_ARRAY_BUFFER: GLenum = 0x8892;
pub(super) const GL_ELEMENT_ARRAY_BUFFER: GLenum = 0x8893;
pub(super) const GL_ARRAY_BUFFER_BINDING: GLenum = 0x8894;
pub(super) const GL_STREAM_DRAW: GLenum = 0x88E0;
pub(super) const GL_DYNAMIC_DRAW: GLenum = 0x88E8;
pub(super) const GL_PIXEL_PACK_BUFFER: GLenum = 0x88EB;
pub(super) const GL_PIXEL_UNPACK_BUFFER: GLenum = 0x88EC;
pub(super) const GL_PIXEL_PACK_BUFFER_BINDING: GLenum = 0x88ED;
pub(super) const GL_PIXEL_UNPACK_BUFFER_BINDING: GLenum = 0x88EF;
pub(super) const GL_DEPTH24_STENCIL8: GLenum = 0x88F0;
pub(super) const GL_SAMPLER_BINDING: GLenum = 0x8919;
pub(super) const GL_FRAGMENT_SHADER: GLenum = 0x8B30;
pub(super) const GL_VERTEX_SHADER: GLenum = 0x8B31;
pub(super) const GL_COMPILE_STATUS: GLenum = 0x8B81;
pub(super) const GL_LINK_STATUS: GLenum = 0x8B82;
pub(super) const GL_INFO_LOG_LENGTH: GLenum = 0x8B84;
pub(super) const GL_CURRENT_PROGRAM: GLenum = 0x8B8D;
pub(super) const GL_STENCIL_BACK_REF: GLenum = 0x8CA3;
pub(super) const GL_STENCIL_BACK_VALUE_MASK: GLenum = 0x8CA4;
pub(super) const GL_STENCIL_BACK_WRITEMASK: GLenum = 0x8CA5;
pub(super) const GL_DRAW_FRAMEBUFFER_BINDING: GLenum = 0x8CA6;
pub(super) const GL_RENDERBUFFER_BINDING: GLenum = 0x8CA7;
pub(super) const GL_READ_FRAMEBUFFER: GLenum = 0x8CA8;
pub(super) const GL_DRAW_FRAMEBUFFER: GLenum = 0x8CA9;
pub(super) const GL_READ_FRAMEBUFFER_BINDING: GLenum = 0x8CAA;
pub(super) const GL_RASTERIZER_DISCARD: GLenum = 0x8C89;
pub(super) const GL_FRAMEBUFFER_COMPLETE: GLenum = 0x8CD5;
pub(super) const GL_COLOR_ATTACHMENT0: GLenum = 0x8CE0;
pub(super) const GL_FRAMEBUFFER: GLenum = 0x8D40;
pub(super) const GL_RENDERBUFFER: GLenum = 0x8D41;
pub(super) const GL_MAX_SAMPLES: GLenum = 0x8D57;
pub(super) const GL_FRAMEBUFFER_SRGB: GLenum = 0x8DB9;
pub(super) const GL_SAMPLE_MASK: GLenum = 0x8E51;

// Dynamically resolved GL 3.3 Core / GLES 3.0 function table.
#[derive(Clone, Copy)]
#[allow(non_snake_case)]
pub(super) struct GlFns {
    pub(super) glGetError: unsafe extern "system" fn() -> GLenum,
    pub(super) glGetString: unsafe extern "system" fn(name: GLenum) -> *const u8,
    pub(super) glGetIntegerv: unsafe extern "system" fn(pname: GLenum, data: *mut GLint),
    pub(super) glGetFloatv: unsafe extern "system" fn(pname: GLenum, data: *mut GLfloat),
    pub(super) glGetBooleanv: unsafe extern "system" fn(pname: GLenum, data: *mut GLboolean),
    pub(super) glIsEnabled: unsafe extern "system" fn(cap: GLenum) -> GLboolean,

    pub(super) glEnable: unsafe extern "system" fn(cap: GLenum),
    pub(super) glDisable: unsafe extern "system" fn(cap: GLenum),
    pub(super) glViewport: unsafe extern "system" fn(x: GLint, y: GLint, width: GLsizei, height: GLsizei),
    pub(super) glScissor: unsafe extern "system" fn(x: GLint, y: GLint, width: GLsizei, height: GLsizei),
    pub(super) glBlendFuncSeparate: unsafe extern "system" fn(
        sfactorRGB: GLenum,
        dfactorRGB: GLenum,
        sfactorAlpha: GLenum,
        dfactorAlpha: GLenum,
    ),
    pub(super) glBlendEquationSeparate: unsafe extern "system" fn(modeRGB: GLenum, modeAlpha: GLenum),
    pub(super) glColorMask: unsafe extern "system" fn(r: GLboolean, g: GLboolean, b: GLboolean, a: GLboolean),
    pub(super) glDepthMask: unsafe extern "system" fn(flag: GLboolean),
    pub(super) glCullFace: unsafe extern "system" fn(mode: GLenum),
    pub(super) glFrontFace: unsafe extern "system" fn(mode: GLenum),
    pub(super) glPolygonMode: Option<unsafe extern "system" fn(face: GLenum, mode: GLenum)>,
    pub(super) glStencilFunc: unsafe extern "system" fn(func: GLenum, r: GLint, mask: GLuint),
    pub(super) glStencilFuncSeparate:
        unsafe extern "system" fn(face: GLenum, func: GLenum, r: GLint, mask: GLuint),
    pub(super) glStencilOp: unsafe extern "system" fn(fail: GLenum, zfail: GLenum, zpass: GLenum),
    pub(super) glStencilOpSeparate:
        unsafe extern "system" fn(face: GLenum, fail: GLenum, zfail: GLenum, zpass: GLenum),
    pub(super) glStencilMask: unsafe extern "system" fn(mask: GLuint),
    pub(super) glStencilMaskSeparate: unsafe extern "system" fn(face: GLenum, mask: GLuint),
    pub(super) glClearColor: unsafe extern "system" fn(r: GLfloat, g: GLfloat, b: GLfloat, a: GLfloat),
    pub(super) glClearStencil: unsafe extern "system" fn(s: GLint),
    pub(super) glClear: unsafe extern "system" fn(mask: GLbitfield),
    pub(super) glPixelStorei: unsafe extern "system" fn(pname: GLenum, param: GLint),

    pub(super) glCreateShader: unsafe extern "system" fn(shader_type: GLenum) -> GLuint,
    pub(super) glShaderSource: unsafe extern "system" fn(
        shader: GLuint,
        count: GLsizei,
        string: *const *const c_char,
        length: *const GLint,
    ),
    pub(super) glCompileShader: unsafe extern "system" fn(shader: GLuint),
    pub(super) glGetShaderiv: unsafe extern "system" fn(shader: GLuint, pname: GLenum, params: *mut GLint),
    pub(super) glGetShaderInfoLog: unsafe extern "system" fn(
        shader: GLuint,
        buf_size: GLsizei,
        length: *mut GLsizei,
        info_log: *mut c_char,
    ),
    pub(super) glDeleteShader: unsafe extern "system" fn(shader: GLuint),

    pub(super) glCreateProgram: unsafe extern "system" fn() -> GLuint,
    pub(super) glAttachShader: unsafe extern "system" fn(program: GLuint, shader: GLuint),
    pub(super) glLinkProgram: unsafe extern "system" fn(program: GLuint),
    pub(super) glGetProgramiv: unsafe extern "system" fn(program: GLuint, pname: GLenum, params: *mut GLint),
    pub(super) glGetProgramInfoLog: unsafe extern "system" fn(
        program: GLuint,
        buf_size: GLsizei,
        length: *mut GLsizei,
        info_log: *mut c_char,
    ),
    pub(super) glDeleteProgram: unsafe extern "system" fn(program: GLuint),
    pub(super) glUseProgram: unsafe extern "system" fn(program: GLuint),
    pub(super) glGetUniformLocation:
        unsafe extern "system" fn(program: GLuint, name: *const c_char) -> GLint,
    pub(super) glUniform1i: unsafe extern "system" fn(loc: GLint, v0: GLint),
    pub(super) glUniform2i: unsafe extern "system" fn(loc: GLint, v0: GLint, v1: GLint),
    pub(super) glUniform4i: unsafe extern "system" fn(loc: GLint, v0: GLint, v1: GLint, v2: GLint, v3: GLint),
    pub(super) glUniform2f: unsafe extern "system" fn(loc: GLint, v0: GLfloat, v1: GLfloat),
    pub(super) glUniform3f: unsafe extern "system" fn(loc: GLint, v0: GLfloat, v1: GLfloat, v2: GLfloat),
    pub(super) glUniform4f:
        unsafe extern "system" fn(loc: GLint, v0: GLfloat, v1: GLfloat, v2: GLfloat, v3: GLfloat),

    pub(super) glGenVertexArrays: unsafe extern "system" fn(n: GLsizei, arrays: *mut GLuint),
    pub(super) glDeleteVertexArrays: unsafe extern "system" fn(n: GLsizei, arrays: *const GLuint),
    pub(super) glBindVertexArray: unsafe extern "system" fn(array: GLuint),
    pub(super) glGenBuffers: unsafe extern "system" fn(n: GLsizei, buffers: *mut GLuint),
    pub(super) glDeleteBuffers: unsafe extern "system" fn(n: GLsizei, buffers: *const GLuint),
    pub(super) glBindBuffer: unsafe extern "system" fn(target: GLenum, buffer: GLuint),
    pub(super) glBufferData: unsafe extern "system" fn(
        target: GLenum,
        size: GLsizeiptr,
        data: *const c_void,
        usage: GLenum,
    ),
    pub(super) glEnableVertexAttribArray: unsafe extern "system" fn(index: GLuint),
    pub(super) glDisableVertexAttribArray: unsafe extern "system" fn(index: GLuint),
    pub(super) glVertexAttribPointer: unsafe extern "system" fn(
        index: GLuint,
        size: GLint,
        ty: GLenum,
        normalized: GLboolean,
        stride: GLsizei,
        pointer: *const c_void,
    ),

    pub(super) glDrawArrays: unsafe extern "system" fn(mode: GLenum, first: GLint, count: GLsizei),
    pub(super) glDrawElements: unsafe extern "system" fn(
        mode: GLenum,
        count: GLsizei,
        ty: GLenum,
        indices: *const c_void,
    ),

    pub(super) glGenTextures: unsafe extern "system" fn(n: GLsizei, textures: *mut GLuint),
    pub(super) glDeleteTextures: unsafe extern "system" fn(n: GLsizei, textures: *const GLuint),
    pub(super) glActiveTexture: unsafe extern "system" fn(texture: GLenum),
    pub(super) glBindTexture: unsafe extern "system" fn(target: GLenum, texture: GLuint),
    pub(super) glTexImage2D: unsafe extern "system" fn(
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
    pub(super) glTexSubImage2D: unsafe extern "system" fn(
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
    pub(super) glTexParameteri: unsafe extern "system" fn(target: GLenum, pname: GLenum, param: GLint),

    pub(super) glGenSamplers: unsafe extern "system" fn(n: GLsizei, samplers: *mut GLuint),
    pub(super) glDeleteSamplers: unsafe extern "system" fn(n: GLsizei, samplers: *const GLuint),
    pub(super) glBindSampler: unsafe extern "system" fn(unit: GLuint, sampler: GLuint),
    pub(super) glSamplerParameteri: unsafe extern "system" fn(sampler: GLuint, pname: GLenum, param: GLint),
    pub(super) glSamplerParameterf: unsafe extern "system" fn(sampler: GLuint, pname: GLenum, param: GLfloat),

    pub(super) glGenFramebuffers: unsafe extern "system" fn(n: GLsizei, framebuffers: *mut GLuint),
    pub(super) glDeleteFramebuffers: unsafe extern "system" fn(n: GLsizei, framebuffers: *const GLuint),
    pub(super) glBindFramebuffer: unsafe extern "system" fn(target: GLenum, framebuffer: GLuint),
    pub(super) glFramebufferTexture2D: unsafe extern "system" fn(
        target: GLenum,
        attachment: GLenum,
        textarget: GLenum,
        texture: GLuint,
        level: GLint,
    ),
    pub(super) glFramebufferRenderbuffer: unsafe extern "system" fn(
        target: GLenum,
        attachment: GLenum,
        renderbuffertarget: GLenum,
        renderbuffer: GLuint,
    ),
    pub(super) glCheckFramebufferStatus: unsafe extern "system" fn(target: GLenum) -> GLenum,
    pub(super) glBlitFramebuffer: unsafe extern "system" fn(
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

    pub(super) glGenRenderbuffers: unsafe extern "system" fn(n: GLsizei, renderbuffers: *mut GLuint),
    pub(super) glDeleteRenderbuffers: unsafe extern "system" fn(n: GLsizei, renderbuffers: *const GLuint),
    pub(super) glBindRenderbuffer: unsafe extern "system" fn(target: GLenum, renderbuffer: GLuint),
    pub(super) glRenderbufferStorage: unsafe extern "system" fn(
        target: GLenum,
        internalformat: GLenum,
        width: GLsizei,
        height: GLsizei,
    ),
    pub(super) glRenderbufferStorageMultisample: unsafe extern "system" fn(
        target: GLenum,
        samples: GLsizei,
        internalformat: GLenum,
        width: GLsizei,
        height: GLsizei,
    ),
    pub(super) glReadBuffer: unsafe extern "system" fn(src: GLenum),
    pub(super) glReadPixels: unsafe extern "system" fn(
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
    pub(super) unsafe fn load(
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

            glDrawArrays: sym!(c"glDrawArrays"),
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
    pub(super) unsafe fn get_int(&self, pname: GLenum) -> GLint {
        let mut v: GLint = 0;
        (self.glGetIntegerv)(pname, &mut v);
        v
    }

    #[inline]
    pub(super) unsafe fn get_bool(&self, pname: GLenum) -> bool {
        let mut v: GLboolean = 0;
        (self.glGetBooleanv)(pname, &mut v);
        v != 0
    }

    #[inline]
    pub(super) unsafe fn drain_errors(&self) {
        while (self.glGetError)() != GL_NO_ERROR {}
    }
}
