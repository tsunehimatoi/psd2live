//! Native cross-platform OpenGL 3.3 Core & OpenGL ES 3.0 `GpuBackend` (`P2L_GPU_BACKEND_OPENGL`).
//!
//! Dynamically resolves GL 3.3 Core / GLES 3.0 entrypoints with zero external crate dependencies,
//! preserves host OpenGL state across every entry point for safe context sharing, and matches
//! `SoftwareBackend`, `D3d12Backend`, and `MetalBackend` across every `LowOp`.

mod context;
mod render;
mod state;
mod sys;

use state::*;
use sys::*;
use std::collections::HashMap;
use std::ffi::{c_char, c_void, CStr, CString};
use std::marker::PhantomData;
use std::ptr;

/// Host-provided OpenGL / OpenGL ES procedure loader callback (`wglGetProcAddress`,
/// `glXGetProcAddress`, `eglGetProcAddress`, `NSLookupAndBindSymbol`, `glutin::display::get_proc_address`, etc.).
pub use super::GlGetProcAddress;
pub use state::OpenGlTarget;

/// Cross-platform OpenGL 3.3 Core & OpenGL ES 3.0 GPU backend.
pub struct OpenGlBackend {
    gl: GlFns,
    is_gles: bool,
    adapter_name: CString,
    max_samples: u32,
    max_texture_size: u32,

    prog_mesh: MeshProgram,
    prog_comp: CompositeProgram,
    prog_down: DownsampleProgram,

    vao_empty: GLuint,
    vao_inline: GLuint,
    inline_pos_vbo: GLuint,
    inline_uv_vbo: GLuint,
    inline_idx_ibo: GLuint,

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

impl OpenGlBackend {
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
            let p_down = match link_program(&gl, header, FULLSCREEN_VS_BODY, DOWNSAMPLE_FS_BODY) {
                Ok(p) => p,
                Err(e) => {
                    (gl.glDeleteProgram)(p_mesh);
                    (gl.glDeleteProgram)(p_comp);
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

            (gl.glUseProgram)(p_down);
            (gl.glUniform1i)((gl.glGetUniformLocation)(p_down, c"u_tex0".as_ptr()), 0);
            let prog_down = DownsampleProgram {
                prog: p_down,
                u_inv_src_size: (gl.glGetUniformLocation)(p_down, c"u_inv_src_size".as_ptr()),
            };

            // VAOs & streaming VBOs
            let mut vaos = [0u32; 2];
            (gl.glGenVertexArrays)(2, vaos.as_mut_ptr());
            let [vao_empty, vao_inline] = vaos;

            let mut bufs = [0u32; 3];
            (gl.glGenBuffers)(3, bufs.as_mut_ptr());
            let [inline_pos_vbo, inline_uv_vbo, inline_idx_ibo] = bufs;

            (gl.glBindVertexArray)(vao_inline);
            (gl.glBindBuffer)(GL_ARRAY_BUFFER, inline_pos_vbo);
            (gl.glEnableVertexAttribArray)(0);
            (gl.glVertexAttribPointer)(0, 2, GL_FLOAT, 0, 8, ptr::null());
            (gl.glBindBuffer)(GL_ARRAY_BUFFER, inline_uv_vbo);
            (gl.glEnableVertexAttribArray)(1);
            (gl.glVertexAttribPointer)(1, 2, GL_FLOAT, 0, 8, ptr::null());
            (gl.glBindBuffer)(GL_ELEMENT_ARRAY_BUFFER, inline_idx_ibo);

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
                prog_down,
                vao_empty,
                vao_inline,
                inline_pos_vbo,
                inline_uv_vbo,
                inline_idx_ibo,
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
}

impl Drop for OpenGlBackend {
    fn drop(&mut self) {
        unsafe {
            let gl = &self.gl;
            // Guard against segfaults if the host window already destroyed or unbound the GL context.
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
            let vaos = [self.vao_empty, self.vao_inline];
            (gl.glDeleteVertexArrays)(vaos.len() as GLsizei, vaos.as_ptr());
            let bufs = [
                self.inline_pos_vbo,
                self.inline_uv_vbo,
                self.inline_idx_ibo,
            ];
            (gl.glDeleteBuffers)(bufs.len() as GLsizei, bufs.as_ptr());
            (gl.glDeleteProgram)(self.prog_mesh.prog);
            (gl.glDeleteProgram)(self.prog_comp.prog);
            (gl.glDeleteProgram)(self.prog_down.prog);
        }
    }
}

// ---------------------------------------------------------------------------
// Platform-Independent Unit Tests
// ---------------------------------------------------------------------------

#[cfg(test)]
mod common_tests {
    use super::*;
    use std::ffi::c_char;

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

#[cfg(all(test, target_os = "windows", feature = "gpu-software"))]
mod tests {
    use super::*;
    use crate::gpu::driver_turn::DriverTurn;
    use crate::gpu::{
        software::SoftwareBackend, CullMode, FrameScratch, GpuBackend, GpuEngine, HwBlend, LowOp,
        MaskSampling, MeshShaderMode, MipLevel, PassTarget, StencilMode, TriSource,
        BACKEND_OPENGL, CMD_BEGIN_GROUP, CMD_DRAW_LEAF, CMD_END_GROUP, CMD_TEXTURE_QUAD,
        FILTER_NEAREST, FILTER_TRILINEAR, LEAF_FLAG_CULL_BACKFACES, LEAF_FLAG_INVERT_MASK,
        PIXEL_RGBA8_PREMUL, PIXEL_RGBA8_STRAIGHT, QUAD_FLAG_NEAREST_MAG,
    };
    use std::ffi::c_char;
    use std::mem::transmute;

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

                    // Verify masked inside-left (20, 20), masked-out right (44, 20), backdrop (2, 2).
                    for &(px, py) in &[(20usize, 20usize), (44, 20), (2, 2)] {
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
                // Clipped TextureQuad inside (12..18 x 44..50)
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
            // (20,52): outside clipped TextureQuad (transparent)
            // (15,47): inside clipped TextureQuad (green)
            for &(px, py) in &[
                (8usize, 8usize),
                (40, 8),
                (20, 52),
                (15, 47),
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
