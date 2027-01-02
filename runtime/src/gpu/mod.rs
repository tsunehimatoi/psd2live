//! Unified multi-platform 2D GPU rendering subsystem (`p2l_gpu_*`, ABI 1.9).
//!
//! Shares the host's native device/context across Metal, Direct3D 12, Direct3D 11, OpenGL / GLES,
//! and Vulkan, alongside a reference `SoftwareBackend` for headless conformance testing.

#[cfg(feature = "gpu-software")]
pub mod software;

#[cfg(all(feature = "gpu-metal", any(target_os = "macos", target_os = "ios")))]
pub mod metal;

#[cfg(all(feature = "gpu-d3d12", target_os = "windows"))]
pub mod d3d12;

#[cfg(all(feature = "gpu-d3d11", target_os = "windows"))]
pub mod d3d11;

#[cfg(all(feature = "gpu-opengl", not(target_arch = "wasm32")))]
pub mod opengl;

#[cfg(all(feature = "gpu-vulkan", not(target_arch = "wasm32")))]
pub mod vulkan;

#[cfg(all(
    test,
    feature = "gpu-software",
    not(target_arch = "wasm32"),
    any(feature = "gpu-opengl", feature = "gpu-vulkan")
))]
mod driver_turn;

#[cfg(test)]
mod d3d_test_support;

mod types;
#[cfg(p2l_has_gpu_backend)]
mod engine;

pub use types::*;
#[cfg(p2l_has_gpu_backend)]
pub(crate) use engine::GpuEngine;

use crate::ffi::Handle;
use crate::render::Affine;
use std::ffi::{c_void, CStr};

// --- Public FFI opaque wrappers ---

pub(crate) enum EngineVariant {
    #[cfg(feature = "gpu-software")]
    Software(GpuEngine<software::SoftwareBackend>),
    #[cfg(all(feature = "gpu-metal", any(target_os = "macos", target_os = "ios")))]
    Metal(GpuEngine<metal::MetalBackend>),
    #[cfg(all(feature = "gpu-d3d12", target_os = "windows"))]
    D3d12(GpuEngine<d3d12::D3d12Backend>),
    #[cfg(all(feature = "gpu-d3d11", target_os = "windows"))]
    D3d11(GpuEngine<d3d11::D3d11Backend>),
    #[cfg(all(feature = "gpu-opengl", not(target_arch = "wasm32")))]
    OpenGl(GpuEngine<opengl::OpenGlBackend>),
    #[cfg(all(feature = "gpu-vulkan", not(target_arch = "wasm32")))]
    Vulkan(GpuEngine<vulkan::VulkanBackend>),
}

pub(crate) enum TargetVariant {
    #[cfg(feature = "gpu-software")]
    Software {
        inner: software::SoftwareTarget,
        scale: u32,
    },
    #[cfg(all(feature = "gpu-metal", any(target_os = "macos", target_os = "ios")))]
    Metal {
        inner: metal::MetalTarget,
        scale: u32,
    },
    #[cfg(all(feature = "gpu-d3d12", target_os = "windows"))]
    D3d12 {
        inner: d3d12::D3d12Target,
        scale: u32,
    },
    #[cfg(all(feature = "gpu-d3d11", target_os = "windows"))]
    D3d11 {
        inner: d3d11::D3d11Target,
        scale: u32,
    },
    #[cfg(all(feature = "gpu-opengl", not(target_arch = "wasm32")))]
    OpenGl {
        inner: opengl::OpenGlTarget,
        scale: u32,
    },
    #[cfg(all(feature = "gpu-vulkan", not(target_arch = "wasm32")))]
    Vulkan {
        inner: vulkan::VulkanTarget,
        scale: u32,
    },
}

pub struct GpuDevice {
    pub(crate) engine: EngineVariant,
}

pub struct GpuRenderTarget {
    pub(crate) target: TargetVariant,
}

#[cfg(p2l_has_gpu_backend)]
macro_rules! dispatch_engine {
    ($engine:expr, |$e:ident| $body:expr) => {
        match $engine {
            #[cfg(feature = "gpu-software")]
            EngineVariant::Software($e) => $body,
            #[cfg(all(feature = "gpu-metal", any(target_os = "macos", target_os = "ios")))]
            EngineVariant::Metal($e) => $body,
            #[cfg(all(feature = "gpu-d3d12", target_os = "windows"))]
            EngineVariant::D3d12($e) => $body,
            #[cfg(all(feature = "gpu-d3d11", target_os = "windows"))]
            EngineVariant::D3d11($e) => $body,
            #[cfg(all(feature = "gpu-opengl", not(target_arch = "wasm32")))]
            EngineVariant::OpenGl($e) => $body,
            #[cfg(all(feature = "gpu-vulkan", not(target_arch = "wasm32")))]
            EngineVariant::Vulkan($e) => $body,
        }
    };
}

#[cfg(p2l_has_gpu_backend)]
macro_rules! dispatch_target {
    ($engine:expr, $target:expr, |$e:ident, $inner:ident, $scale:ident| $body:expr, fallback: $fallback:expr) => {
        match ($engine, $target) {
            #[cfg(feature = "gpu-software")]
            (EngineVariant::Software($e), TargetVariant::Software { inner: $inner, scale: $scale }) => $body,
            #[cfg(all(feature = "gpu-metal", any(target_os = "macos", target_os = "ios")))]
            (EngineVariant::Metal($e), TargetVariant::Metal { inner: $inner, scale: $scale }) => $body,
            #[cfg(all(feature = "gpu-d3d12", target_os = "windows"))]
            (EngineVariant::D3d12($e), TargetVariant::D3d12 { inner: $inner, scale: $scale }) => $body,
            #[cfg(all(feature = "gpu-d3d11", target_os = "windows"))]
            (EngineVariant::D3d11($e), TargetVariant::D3d11 { inner: $inner, scale: $scale }) => $body,
            #[cfg(all(feature = "gpu-opengl", not(target_arch = "wasm32")))]
            (EngineVariant::OpenGl($e), TargetVariant::OpenGl { inner: $inner, scale: $scale }) => $body,
            #[cfg(all(feature = "gpu-vulkan", not(target_arch = "wasm32")))]
            (EngineVariant::Vulkan($e), TargetVariant::Vulkan { inner: $inner, scale: $scale }) => $body,
            #[allow(unreachable_patterns)]
            _ => $fallback,
        }
    };
    ($engine:expr, $target:expr, |$e:ident, $inner:ident| $body:expr, fallback: $fallback:expr) => {
        match ($engine, $target) {
            #[cfg(feature = "gpu-software")]
            (EngineVariant::Software($e), TargetVariant::Software { inner: $inner, .. }) => $body,
            #[cfg(all(feature = "gpu-metal", any(target_os = "macos", target_os = "ios")))]
            (EngineVariant::Metal($e), TargetVariant::Metal { inner: $inner, .. }) => $body,
            #[cfg(all(feature = "gpu-d3d12", target_os = "windows"))]
            (EngineVariant::D3d12($e), TargetVariant::D3d12 { inner: $inner, .. }) => $body,
            #[cfg(all(feature = "gpu-d3d11", target_os = "windows"))]
            (EngineVariant::D3d11($e), TargetVariant::D3d11 { inner: $inner, .. }) => $body,
            #[cfg(all(feature = "gpu-opengl", not(target_arch = "wasm32")))]
            (EngineVariant::OpenGl($e), TargetVariant::OpenGl { inner: $inner, .. }) => $body,
            #[cfg(all(feature = "gpu-vulkan", not(target_arch = "wasm32")))]
            (EngineVariant::Vulkan($e), TargetVariant::Vulkan { inner: $inner, .. }) => $body,
            #[allow(unreachable_patterns)]
            _ => $fallback,
        }
    };
}

#[cfg(p2l_has_gpu_backend)]
macro_rules! dispatch_create_target {
    ($engine:expr) => {
        match $engine {
            #[cfg(feature = "gpu-software")]
            EngineVariant::Software(e) => Some(GpuRenderTarget {
                target: TargetVariant::Software {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
            #[cfg(all(feature = "gpu-metal", any(target_os = "macos", target_os = "ios")))]
            EngineVariant::Metal(e) => Some(GpuRenderTarget {
                target: TargetVariant::Metal {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
            #[cfg(all(feature = "gpu-d3d12", target_os = "windows"))]
            EngineVariant::D3d12(e) => Some(GpuRenderTarget {
                target: TargetVariant::D3d12 {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
            #[cfg(all(feature = "gpu-d3d11", target_os = "windows"))]
            EngineVariant::D3d11(e) => Some(GpuRenderTarget {
                target: TargetVariant::D3d11 {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
            #[cfg(all(feature = "gpu-opengl", not(target_arch = "wasm32")))]
            EngineVariant::OpenGl(e) => Some(GpuRenderTarget {
                target: TargetVariant::OpenGl {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
            #[cfg(all(feature = "gpu-vulkan", not(target_arch = "wasm32")))]
            EngineVariant::Vulkan(e) => Some(GpuRenderTarget {
                target: TargetVariant::Vulkan {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
        }
    };
}

impl GpuDevice {
    #[cfg(feature = "gpu-software")]
    pub fn new_software() -> Result<Self, String> {
        Ok(Self {
            engine: EngineVariant::Software(GpuEngine::new(software::SoftwareBackend::new())),
        })
    }

    #[cfg(not(feature = "gpu-software"))]
    pub fn new_software() -> Result<Self, String> {
        Err("Software GPU backend is disabled in this build (enable feature `gpu-software`)".to_string())
    }

    #[cfg(all(feature = "gpu-metal", any(target_os = "macos", target_os = "ios")))]
    pub fn new_metal(device: u64, queue: u64) -> Result<Self, String> {
        let backend = metal::MetalBackend::new(device, queue)?;
        Ok(Self {
            engine: EngineVariant::Metal(GpuEngine::new(backend)),
        })
    }

    #[cfg(not(all(feature = "gpu-metal", any(target_os = "macos", target_os = "ios"))))]
    pub fn new_metal(_device: u64, _queue: u64) -> Result<Self, String> {
        #[cfg(not(any(target_os = "macos", target_os = "ios")))]
        return Err("Metal GPU backend is only available on macOS and iOS".to_string());
        #[cfg(any(target_os = "macos", target_os = "ios"))]
        return Err("Metal GPU backend is disabled in this build (enable feature `gpu-metal`)".to_string());
    }

    #[cfg(all(feature = "gpu-d3d12", target_os = "windows"))]
    pub fn new_d3d12(device: u64, queue: u64) -> Result<Self, String> {
        let backend = d3d12::D3d12Backend::new(device, queue)?;
        Ok(Self {
            engine: EngineVariant::D3d12(GpuEngine::new(backend)),
        })
    }

    #[cfg(not(all(feature = "gpu-d3d12", target_os = "windows")))]
    pub fn new_d3d12(_device: u64, _queue: u64) -> Result<Self, String> {
        #[cfg(not(target_os = "windows"))]
        return Err("Direct3D 12 GPU backend is only available on Windows".to_string());
        #[cfg(target_os = "windows")]
        return Err("Direct3D 12 GPU backend is disabled in this build (enable feature `gpu-d3d12`)".to_string());
    }

    #[cfg(all(feature = "gpu-opengl", not(target_arch = "wasm32")))]
    pub fn new_opengl(
        loader: Option<GlGetProcAddress>,
        user: *mut c_void,
        is_gles: bool,
    ) -> Result<Self, String> {
        let backend = opengl::OpenGlBackend::new(loader, user, is_gles)?;
        Ok(Self {
            engine: EngineVariant::OpenGl(GpuEngine::new(backend)),
        })
    }

    #[cfg(not(all(feature = "gpu-opengl", not(target_arch = "wasm32"))))]
    pub fn new_opengl(
        _loader: Option<GlGetProcAddress>,
        _user: *mut c_void,
        _is_gles: bool,
    ) -> Result<Self, String> {
        #[cfg(target_arch = "wasm32")]
        return Err("OpenGL GPU backend is not available on wasm32".to_string());
        #[cfg(not(target_arch = "wasm32"))]
        return Err("OpenGL GPU backend is disabled in this build (enable feature `gpu-opengl`)".to_string());
    }

    #[cfg(all(feature = "gpu-opengl", not(target_arch = "wasm32")))]
    pub fn new_opengl_current(is_gles: bool) -> Result<Self, String> {
        let backend = opengl::OpenGlBackend::new_current(is_gles)?;
        Ok(Self {
            engine: EngineVariant::OpenGl(GpuEngine::new(backend)),
        })
    }

    #[cfg(not(all(feature = "gpu-opengl", not(target_arch = "wasm32"))))]
    pub fn new_opengl_current(_is_gles: bool) -> Result<Self, String> {
        #[cfg(target_arch = "wasm32")]
        return Err("OpenGL GPU backend is not available on wasm32".to_string());
        #[cfg(not(target_arch = "wasm32"))]
        return Err("OpenGL GPU backend is disabled in this build (enable feature `gpu-opengl`)".to_string());
    }

    #[cfg(all(feature = "gpu-d3d11", target_os = "windows"))]
    pub fn new_d3d11(device: u64, context: u64) -> Result<Self, String> {
        let backend = d3d11::D3d11Backend::new(device, context)?;
        Ok(Self {
            engine: EngineVariant::D3d11(GpuEngine::new(backend)),
        })
    }

    #[cfg(not(all(feature = "gpu-d3d11", target_os = "windows")))]
    pub fn new_d3d11(_device: u64, _context: u64) -> Result<Self, String> {
        #[cfg(not(target_os = "windows"))]
        return Err("Direct3D 11 GPU backend is only available on Windows".to_string());
        #[cfg(target_os = "windows")]
        return Err("Direct3D 11 GPU backend is disabled in this build (enable feature `gpu-d3d11`)".to_string());
    }

    #[cfg(all(feature = "gpu-vulkan", not(target_arch = "wasm32")))]
    pub fn new_vulkan(init: Option<&VulkanInit>) -> Result<Self, String> {
        let backend = vulkan::VulkanBackend::new(init)?;
        Ok(Self {
            engine: EngineVariant::Vulkan(GpuEngine::new(backend)),
        })
    }

    #[cfg(not(all(feature = "gpu-vulkan", not(target_arch = "wasm32"))))]
    pub fn new_vulkan(_init: Option<&VulkanInit>) -> Result<Self, String> {
        #[cfg(target_arch = "wasm32")]
        return Err("Vulkan GPU backend is not available on wasm32".to_string());
        #[cfg(not(target_arch = "wasm32"))]
        return Err("Vulkan GPU backend is disabled in this build (enable feature `gpu-vulkan`)".to_string());
    }
}

#[cfg(p2l_has_gpu_backend)]
impl GpuDevice {
    pub fn backend_kind(&self) -> i32 {
        dispatch_engine!(&self.engine, |e| e.backend.backend_kind())
    }

    pub fn adapter_name_cstr(&self) -> &CStr {
        dispatch_engine!(&self.engine, |e| e.backend.adapter_name_cstr())
    }

    pub fn upload_texture(
        &mut self,
        pixels: Option<&[u8]>,
        width: u32,
        height: u32,
        format: i32,
        mipmaps: bool,
        filtering: i32,
    ) -> Option<u32> {
        dispatch_engine!(&mut self.engine, |e| e.upload_texture(
            pixels, width, height, format, mipmaps, filtering
        ))
    }

    pub fn update_texture(
        &mut self,
        tex_id: u32,
        x: u32,
        y: u32,
        w: u32,
        h: u32,
        pixels: &[u8],
        format: i32,
    ) -> bool {
        dispatch_engine!(&mut self.engine, |e| e.update_texture(
            tex_id, x, y, w, h, pixels, format
        ))
    }

    pub fn set_texture_filtering(&mut self, tex_id: u32, filtering: i32) -> bool {
        dispatch_engine!(&mut self.engine, |e| e.backend.set_texture_filtering(tex_id, filtering))
    }

    pub fn free_texture(&mut self, tex_id: u32) {
        dispatch_engine!(&mut self.engine, |e| e.backend.free_texture(tex_id))
    }

    pub fn sync_mesh(
        &mut self,
        mesh_id: u32,
        positions: Option<&[f32]>,
        uvs: Option<&[f32]>,
        indices: Option<&[u32]>,
    ) -> bool {
        dispatch_engine!(&mut self.engine, |e| e.sync_mesh(
            mesh_id, positions, uvs, indices
        ))
    }

    pub fn free_mesh(&mut self, mesh_id: u32) {
        dispatch_engine!(&mut self.engine, |e| e.free_mesh(mesh_id))
    }

    pub fn create_target(&mut self) -> Option<GpuRenderTarget> {
        dispatch_create_target!(&mut self.engine)
    }

    pub(crate) fn ensure_target(
        &mut self,
        target: &mut GpuRenderTarget,
        width: u32,
        height: u32,
        samples: u32,
        scale: u32,
    ) -> Option<TargetInfo> {
        dispatch_target!(
            &mut self.engine,
            &mut target.target,
            |e, inner, sc| {
                let info = e.backend.ensure_target(inner, width, height, samples, scale)?;
                *sc = info.effective_scale;
                Some(info)
            },
            fallback: None
        )
    }

    pub fn target_gl_framebuffer(target: &GpuRenderTarget) -> u32 {
        match &target.target {
            #[cfg(all(feature = "gpu-opengl", not(target_arch = "wasm32")))]
            TargetVariant::OpenGl { inner, .. } => inner.resolve_fbo_id(),
            #[allow(unreachable_patterns)]
            _ => 0,
        }
    }

    pub fn notify_target_state(&mut self, target: &mut GpuRenderTarget, native_state: u32) {
        dispatch_target!(
            &mut self.engine,
            &mut target.target,
            |e, inner| e.backend.notify_target_state(inner, native_state),
            fallback: ()
        );
    }

    pub fn read_target_pixels(
        &mut self,
        target: &mut GpuRenderTarget,
        width: u32,
        height: u32,
        out_rgba_premul: &mut [u8],
    ) -> bool {
        dispatch_target!(
            &mut self.engine,
            &mut target.target,
            |e, inner| e.backend.read_target_pixels(inner, width, height, out_rgba_premul),
            fallback: false
        )
    }

    pub fn destroy_target(&mut self, target: GpuRenderTarget) {
        dispatch_target!(
            &mut self.engine,
            target.target,
            |e, inner| e.backend.destroy_target(inner),
            fallback: ()
        );
    }

    #[allow(clippy::too_many_arguments)]
    pub fn draw_rig(
        &mut self,
        target: &mut GpuRenderTarget,
        handle: &Handle,
        page_textures: &[u32],
        width: u32,
        height: u32,
        map: Affine,
    ) -> bool {
        dispatch_target!(
            &mut self.engine,
            &mut target.target,
            |e, inner, ts| e.draw_rig(inner, *ts, handle, page_textures, width, height, map),
            fallback: false
        )
    }

    pub fn draw_canvas_scene(
        &mut self,
        target: &mut GpuRenderTarget,
        width: u32,
        height: u32,
        pixel_transform_4: [f32; 4],
        commands_words: &[u32],
    ) -> bool {
        dispatch_target!(
            &mut self.engine,
            &mut target.target,
            |e, inner, ts| e.draw_canvas_scene(
                inner, *ts, width, height, pixel_transform_4, commands_words
            ),
            fallback: false
        )
    }
}

#[cfg(not(p2l_has_gpu_backend))]
impl GpuDevice {
    pub fn backend_kind(&self) -> i32 {
        match self.engine {}
    }

    pub fn adapter_name_cstr(&self) -> &CStr {
        match self.engine {}
    }

    pub fn upload_texture(
        &mut self,
        _pixels: Option<&[u8]>,
        _width: u32,
        _height: u32,
        _format: i32,
        _mipmaps: bool,
        _filtering: i32,
    ) -> Option<u32> {
        match self.engine {}
    }

    pub fn update_texture(
        &mut self,
        _tex_id: u32,
        _x: u32,
        _y: u32,
        _w: u32,
        _h: u32,
        _pixels: &[u8],
        _format: i32,
    ) -> bool {
        match self.engine {}
    }

    pub fn set_texture_filtering(&mut self, _tex_id: u32, _filtering: i32) -> bool {
        match self.engine {}
    }

    pub fn free_texture(&mut self, _tex_id: u32) {
        match self.engine {}
    }

    pub fn sync_mesh(
        &mut self,
        _mesh_id: u32,
        _positions: Option<&[f32]>,
        _uvs: Option<&[f32]>,
        _indices: Option<&[u32]>,
    ) -> bool {
        match self.engine {}
    }

    pub fn free_mesh(&mut self, _mesh_id: u32) {
        match self.engine {}
    }

    pub fn create_target(&mut self) -> Option<GpuRenderTarget> {
        match self.engine {}
    }

    pub(crate) fn ensure_target(
        &mut self,
        _target: &mut GpuRenderTarget,
        _width: u32,
        _height: u32,
        _samples: u32,
        _scale: u32,
    ) -> Option<TargetInfo> {
        match self.engine {}
    }

    pub fn target_gl_framebuffer(target: &GpuRenderTarget) -> u32 {
        match target.target {}
    }

    pub fn notify_target_state(&mut self, _target: &mut GpuRenderTarget, _native_state: u32) {
        match self.engine {}
    }

    pub fn read_target_pixels(
        &mut self,
        _target: &mut GpuRenderTarget,
        _width: u32,
        _height: u32,
        _out_rgba_premul: &mut [u8],
    ) -> bool {
        match self.engine {}
    }

    pub fn destroy_target(&mut self, _target: GpuRenderTarget) {
        match self.engine {}
    }

    #[allow(clippy::too_many_arguments)]
    pub fn draw_rig(
        &mut self,
        _target: &mut GpuRenderTarget,
        _handle: &Handle,
        _page_textures: &[u32],
        _width: u32,
        _height: u32,
        _map: Affine,
    ) -> bool {
        match self.engine {}
    }

    pub fn draw_canvas_scene(
        &mut self,
        _target: &mut GpuRenderTarget,
        _width: u32,
        _height: u32,
        _pixel_transform_4: [f32; 4],
        _commands_words: &[u32],
    ) -> bool {
        match self.engine {}
    }
}

#[cfg(all(test, feature = "gpu-software"))]
mod tests {
    use super::*;

    /// Draws an isolated group at half opacity around `grouped` and checks that `draw_rig` covers `covered` pixels as
    /// `p2l_render` does. Mesh 1 is a surface slice showing all of a hidden 40x40 host; mesh 2 is a plain 20x20 mesh
    /// apart from it.
    fn check_group_with_a_slice(grouped: &[usize], covered: usize) {
        use crate::rig::*;
        const SIDE: u32 = 100;
        let quad = |id: &str, x: f32, y: f32, size: f32| {
            let mut m = crate::tests::mesh(id, None, vec![]);
            m.page = 0;
            m.geometry = Some(Geometry {
                positions: vec![x, y, x + size, y, x, y + size, x + size, y + size],
                uvs: vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0],
                indices: vec![0, 2, 1, 1, 2, 3],
            });
            m
        };
        let mut host = quad("host", 10.0, 10.0, 40.0);
        host.opacity = 0.0;
        let mut slice = quad("slice", 0.0, 0.0, 0.0);
        slice.geometry.as_mut().unwrap().positions.clear();
        slice.slice_of = Some(0);
        let mut rig = crate::tests::rig(vec![], vec![], vec![host, slice, quad("plain", 70.0, 70.0, 20.0)]);
        rig.canvas.width = SIDE as f32;
        rig.canvas.height = SIDE as f32;
        rig.textures = vec![Texture { width: 4, height: 4, kind: TextureKind::External, data: vec![], uri: "page.png".into() }];
        let composite = Composite {
            blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false,
            opacity: 0.5, multiply: [1.0; 3], screen: [0.0; 3],
        };
        rig.parts = vec![Part {
            id: "Group".into(), name: "Group".into(), visible: true, sketch: false, group_mode: 2, draw_order: 500,
            children: grouped.iter().map(|&m| Child::Mesh(m)).collect(), channels: vec![], composite: composite.clone(), shapes: vec![],
        }];
        rig.render.children = vec![RenderNode::Group(RenderGroup {
            part: Some(0), draw_order: 500, channels: vec![], composite: Some(composite),
            children: grouped.iter().map(|&m| RenderNode::Mesh(m)).collect(),
        })];
        let mut handle = Handle::new(std::sync::Arc::new(crate::ffi::Model::new(rig)));
        let page = [220u8, 80, 50, 255].repeat(16);
        assert!(unsafe { crate::ffi::p2l_render_texture(&mut handle, 0, page.as_ptr(), 4, 4) });

        let count = |pixels: &[u8]| pixels.chunks_exact(4).filter(|p| p[3] != 0).count();
        let mut want = vec![0u8; (SIDE * SIDE * 4) as usize];
        assert!(unsafe { crate::ffi::p2l_render(&mut handle, want.as_mut_ptr(), SIDE, SIDE, std::ptr::null(), 0) });
        assert_eq!(count(&want), covered, "p2l_render");

        let mut gpu = GpuEngine::new(software::SoftwareBackend::new());
        let mut target = gpu.backend.create_target().unwrap();
        gpu.backend.ensure_target(&mut target, SIDE, SIDE, 0, 1).unwrap();
        assert!(gpu.draw_rig(&mut target, 1, &handle, &[], SIDE, SIDE, Affine::scale_and_offset(1.0, 0.0, 0.0)));
        let mut got = vec![0u8; want.len()];
        assert!(gpu.backend.read_target_pixels(&mut target, SIDE, SIDE, &mut got));
        gpu.backend.destroy_target(target);
        assert_eq!(count(&got), covered, "draw_rig");
        let max_diff = want.iter().zip(&got).map(|(&a, &b)| a.abs_diff(b)).max().unwrap();
        assert!(max_diff <= 1, "draw_rig diverged from p2l_render by {max_diff}");
    }

    #[test]
    fn an_isolated_group_of_only_a_surface_slice_draws() {
        check_group_with_a_slice(&[1], 40 * 40);
    }

    #[test]
    fn a_surface_slice_is_not_cut_to_the_plain_meshes_of_its_isolated_group() {
        check_group_with_a_slice(&[1, 2], 40 * 40 + 20 * 20);
    }

    fn push_f32(out: &mut Vec<u32>, v: f32) {
        out.push(v.to_bits());
    }

    #[test]
    fn canvas_scene_stream_renders_groups_masks_blends_and_clipped_quads() {
        let mut dev = GpuDevice::new_software().unwrap();
        assert_eq!(dev.backend_kind(), BACKEND_SOFTWARE);

        // 4x4 red straight RGBA texture and 4x4 half-alpha mask texture.
        let red_rgba = [255u8, 0, 0, 255].repeat(16);
        let blue_rgba = [0u8, 0, 255, 255].repeat(16);
        let mask_rgba = [255u8, 255, 255, 128].repeat(16);

        let tex_red = dev
            .upload_texture(
                Some(&red_rgba),
                4,
                4,
                PIXEL_RGBA8_STRAIGHT,
                true,
                FILTER_TRILINEAR,
            )
            .unwrap();
        let tex_blue = dev
            .upload_texture(
                Some(&blue_rgba),
                4,
                4,
                PIXEL_RGBA8_STRAIGHT,
                true,
                FILTER_TRILINEAR,
            )
            .unwrap();
        let tex_mask = dev
            .upload_texture(
                Some(&mask_rgba),
                4,
                4,
                PIXEL_RGBA8_STRAIGHT,
                false,
                FILTER_BILINEAR,
            )
            .unwrap();

        // Sync full-canvas quad mesh (world 0..32, y down via sy = 1.0 here).
        let pos = [0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0];
        let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
        let idx = [0u32, 2, 1, 1, 2, 3];
        assert!(dev.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));

        let mut target = dev.create_target().unwrap();
        let info = dev.ensure_target(&mut target, 32, 32, 0, 1).unwrap();
        assert!(info.capacity_width >= 64);

        // Build command stream:
        // 1. Blue backdrop leaf (Normal/Over, opacity 1.0)
        // 2. Isolated Group with Screen blend (10) & Over (0), masked by tex_mask (alpha=128/255), containing Red leaf
        let mut cmds = Vec::new();
        cmds.extend_from_slice(&[CMD_DRAW_LEAF, 1, tex_blue, 0, 0, 0]);
        push_f32(&mut cmds, 1.0); // opacity
        for &v in &[1.0, 1.0, 1.0, 0.0, 0.0, 0.0] {
            push_f32(&mut cmds, v);
        }
        cmds.push(0); // 0 masks

        cmds.extend_from_slice(&[CMD_BEGIN_GROUP, 10, 0, 0]); // Screen (10), Over (0)
        push_f32(&mut cmds, 1.0);
        for &v in &[1.0, 1.0, 1.0, 0.0, 0.0, 0.0] {
            push_f32(&mut cmds, v);
        }
        cmds.extend_from_slice(&[1, 1, tex_mask]); // 1 group mask (mesh 1, tex_mask)

        cmds.extend_from_slice(&[CMD_DRAW_LEAF, 1, tex_red, 0, 0, 0]);
        push_f32(&mut cmds, 1.0);
        for &v in &[1.0, 1.0, 1.0, 0.0, 0.0, 0.0] {
            push_f32(&mut cmds, v);
        }
        cmds.push(0);

        cmds.push(CMD_END_GROUP);

        assert!(dev.draw_canvas_scene(&mut target, 32, 32, [1.0, 0.0, 1.0, 0.0], &cmds));

        let mut pixels = vec![0u8; 32 * 32 * 4];
        assert!(dev.read_target_pixels(&mut target, 32, 32, &mut pixels));
        // Screen(blue=(0,0,1), red=(1,0,0)@alpha~0.502) => R ~ 128, G = 0, B = 255, A = 255!
        let center = (16 * 32 + 16) * 4;
        assert!((pixels[center] as i32 - 128).abs() <= 2, "got {:?}", &pixels[center..center + 4]);
        assert_eq!(pixels[center + 1], 0);
        assert_eq!(pixels[center + 2], 255);
        assert_eq!(pixels[center + 3], 255);

        // Test incremental sub-rect texture update + clipped TextureQuad!
        let green_patch = [0u8, 255, 0, 255].repeat(4); // 2x2
        let paint_tex = dev
            .upload_texture(None, 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST)
            .unwrap();
        assert!(dev.update_texture(paint_tex, 0, 0, 2, 2, &green_patch, PIXEL_RGBA8_PREMUL));

        let mut quad_cmds = Vec::new();
        // Clipped TextureQuad inside (12..15 x 12..15)
        quad_cmds.extend_from_slice(&[CMD_TEXTURE_QUAD, paint_tex, QUAD_FLAG_NEAREST_MAG]);
        push_f32(&mut quad_cmds, 1.0);
        for &v in &[0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0] {
            push_f32(&mut quad_cmds, v);
        }
        for &v in &[0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0] {
            push_f32(&mut quad_cmds, v);
        }
        quad_cmds.push(1); // 1 clip rect
        for &v in &[12.0f32, 12.0, 15.0, 15.0] {
            push_f32(&mut quad_cmds, v);
        }

        assert!(dev.draw_canvas_scene(&mut target, 32, 32, [1.0, 0.0, 1.0, 0.0], &quad_cmds));
        assert!(dev.read_target_pixels(&mut target, 32, 32, &mut pixels));

        // Pixel (19, 19) is outside clip rect (12..15) => transparent!
        let outside_px = (19 * 32 + 19) * 4;
        assert_eq!(&pixels[outside_px..outside_px + 4], &[0, 0, 0, 0]);
        // Pixel (13, 13) is inside clip rect (12..15) and top-left half of `paint_tex` => green!
        let clip_px = (13 * 32 + 13) * 4;
        assert_eq!(&pixels[clip_px..clip_px + 4], &[0, 255, 0, 255]);

        dev.destroy_target(target);
    }

    const MASKED_FRAME: u32 = 100;
    /// Reaches past the top-left corner, so its scissor starts at (0, 0) but covers only a small part of the frame.
    const CORNER: [f32; 4] = [-5.0, -5.0, 15.0, 15.0];
    const CENTER: [f32; 4] = [50.0, 50.0, 90.0, 90.0];

    /// An opaque rig whose `areas` (x0, y0, x1, y1), drawn in order, are all clipped by one hidden mesh as large as the
    /// canvas. The mask is on the meshes themselves, or with `grouped` on an isolated group around each.
    fn masked_rig(areas: &[[f32; 4]], grouped: bool) -> Handle {
        on_a_page(masked_quads(areas, grouped, false))
    }

    fn masked_quads(areas: &[[f32; 4]], grouped: bool, invert_mask: bool) -> crate::rig::Rig {
        use crate::rig::*;
        let side = MASKED_FRAME as f32;
        let quad = |id: &str, [x0, y0, x1, y1]: [f32; 4]| {
            let mut m = crate::tests::mesh(id, None, vec![]);
            m.page = 0;
            m.geometry = Some(Geometry {
                uvs: vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0],
                indices: vec![0, 2, 1, 1, 2, 3],
                positions: vec![x0, y0, x1, y0, x0, y1, x1, y1],
            });
            m
        };
        let mut meshes = vec![quad("mask", [0.0, 0.0, side, side])];
        meshes[0].opacity = 0.0;
        for (i, &area) in areas.iter().enumerate() {
            let mut m = quad(&format!("part{i}"), area);
            if !grouped {
                m.masked_by = vec![0];
                m.invert_mask = invert_mask;
            }
            meshes.push(m);
        }
        let mut r = crate::tests::rig(vec![], vec![], meshes);
        r.canvas.width = side;
        r.canvas.height = side;
        r.textures = vec![Texture { kind: TextureKind::External, width: 4, height: 4, uri: "page.png".into(), data: vec![] }];
        for i in 0..areas.len() {
            let mesh = i + 1;
            if !grouped {
                r.render.children.push(RenderNode::Mesh(mesh));
                continue;
            }
            let composite = Composite {
                blend: 0, alpha_blend: 0, masked_by: vec![0], masked_by_parts: vec![], invert_mask,
                opacity: 1.0, multiply: [1.0; 3], screen: [0.0; 3],
            };
            r.parts.push(Part {
                id: format!("G{i}"), name: format!("G{i}"), visible: true, sketch: false, group_mode: 2, draw_order: 500,
                children: vec![Child::Mesh(mesh)], channels: vec![], composite: composite.clone(), shapes: vec![],
            });
            r.render.children.push(RenderNode::Group(RenderGroup {
                part: Some(i), draw_order: 500, channels: vec![], composite: Some(composite), children: vec![RenderNode::Mesh(mesh)],
            }));
        }
        r
    }

    fn on_a_page(r: crate::rig::Rig) -> Handle {
        let mut handle = Handle::new(std::sync::Arc::new(crate::ffi::Model::new(r)));
        let page = [220u8, 80, 50, 255].repeat(16);
        assert!(unsafe { crate::ffi::p2l_render_texture(&mut handle, 0, page.as_ptr(), 4, 4) });
        handle
    }

    /// Draws the rig, checks the frame against `p2l_render`, and returns how many opaque pixels it has and how many mask
    /// passes it took. Where a turned edge meets the center of a pixel, hardware may decide otherwise than `p2l_render`,
    /// so a turned frame may differ in one opaque pixel out of a hundred.
    fn check_masked_rig<B: GpuBackend>(gpu: &mut GpuEngine<B>, handle: &mut Handle, map: Affine) -> (usize, usize) {
        let side = MASKED_FRAME;
        let mut want = vec![0u8; (side * side * 4) as usize];
        let transform = [map.a, map.b, map.c, map.d, map.tx, map.ty];
        assert!(unsafe { crate::ffi::p2l_render(handle, want.as_mut_ptr(), side, side, transform.as_ptr(), 0) });
        let opaque = want.chunks_exact(4).filter(|p| p[3] == 255).count();

        let mut target = gpu.backend.create_target().unwrap();
        gpu.backend.ensure_target(&mut target, side, side, 0, 1).unwrap();
        assert!(gpu.draw_rig(&mut target, 1, handle, &[], side, side, map));
        let mut got = vec![0u8; want.len()];
        assert!(gpu.backend.read_target_pixels(&mut target, side, side, &mut got));
        gpu.backend.destroy_target(target);
        let differs = |(a, b): &(&[u8], &[u8])| a.iter().zip(*b).any(|(a, b)| a.abs_diff(*b) > 1);
        let strays = want.chunks_exact(4).zip(got.chunks_exact(4)).filter(differs).count();
        let allowed = if map.b == 0.0 && map.c == 0.0 { 0 } else { opaque / 100 };
        assert!(strays <= allowed, "draw_rig differs from p2l_render in {strays} of {opaque} pixels at {map:?}");

        let passes = gpu.ops.iter().filter(|op| matches!(op, LowOp::BeginPass { pass: PassTarget::Mask, .. })).count();
        (opaque, passes)
    }

    /// Turned about the middle of the frame, the second one mirrored too.
    fn turned_maps() -> [Affine; 2] {
        let (sin, cos) = 30f32.to_radians().sin_cos();
        let middle = MASKED_FRAME as f32 / 2.0;
        [1.0, -1.0].map(|x| {
            let (a, b, c, d) = (cos * x, -sin, sin * x, cos);
            Affine { a, b, c, d, tx: middle - (a + b) * middle, ty: middle - (c + d) * middle }
        })
    }

    fn check_masks_after_a_part_in_the_corner<B: GpuBackend>(backend: B, grouped: bool) {
        let mut gpu = GpuEngine::new(backend);
        let mut handle = masked_rig(&[CORNER, CENTER], grouped);
        // The mask cuts the corner part to 15x15, wherever the view puts it; the other part is 40x40.
        for offset in [0.0, 6.0] {
            let (opaque, _) = check_masked_rig(&mut gpu, &mut handle, Affine::scale_and_offset(1.0, offset, offset));
            assert_eq!(opaque, 15 * 15 + 40 * 40, "offset {offset}");
        }
        for map in turned_maps() {
            check_masked_rig(&mut gpu, &mut handle, map);
        }
    }

    #[test]
    fn a_part_in_the_top_left_corner_leaves_the_mask_of_later_parts_whole() {
        check_masks_after_a_part_in_the_corner(software::SoftwareBackend::new(), false);
    }

    #[test]
    fn a_group_in_the_top_left_corner_leaves_the_mask_of_later_groups_whole() {
        check_masks_after_a_part_in_the_corner(software::SoftwareBackend::new(), true);
    }

    #[cfg(all(target_os = "windows", feature = "gpu-d3d11"))]
    #[test]
    fn d3d11_a_part_in_the_top_left_corner_leaves_the_mask_of_later_parts_whole() {
        check_masks_after_a_part_in_the_corner(d3d11::D3d11Backend::new(0, 0).unwrap(), false);
    }

    #[cfg(all(target_os = "windows", feature = "gpu-d3d11"))]
    #[test]
    fn d3d11_a_group_in_the_top_left_corner_leaves_the_mask_of_later_groups_whole() {
        check_masks_after_a_part_in_the_corner(d3d11::D3d11Backend::new(0, 0).unwrap(), true);
    }

    fn check_mask_reuse<B: GpuBackend>(backend: B) {
        let mut gpu = GpuEngine::new(backend);
        let inside = [60.0, 60.0, 80.0, 80.0];
        let overlapping = [70.0, 70.0, 95.0, 95.0];
        let frame = [0.0, 0.0, 100.0, 100.0];
        for grouped in [false, true] {
            for (areas, opaque, passes) in [
                ([frame, CENTER], 100 * 100, 1),
                ([CENTER, inside], 40 * 40, 1),
                ([inside, CENTER], 40 * 40, 2),
                ([CENTER, overlapping], 40 * 40 + 25 * 25 - 20 * 20, 2),
            ] {
                let mut handle = masked_rig(&areas, grouped);
                let got = check_masked_rig(&mut gpu, &mut handle, Affine::scale_and_offset(1.0, 0.0, 0.0));
                assert_eq!(got, (opaque, passes), "{areas:?}, grouped: {grouped}");
                // Turned areas take up other rectangles, so only the picture tells whether a mask was reused rightly.
                for map in turned_maps() {
                    check_masked_rig(&mut gpu, &mut handle, map);
                }
            }
        }
    }

    #[cfg(all(any(feature = "gpu-opengl", feature = "gpu-vulkan"), not(target_arch = "wasm32")))]
    #[test]
    fn layers_and_masks_are_cleared_one_pixel_past_the_area_drawn() {
        for pass in [PassTarget::Layer(0), PassTarget::Mask] {
            assert_eq!(area_to_clear(pass, [8, 9, 4, 5], 64, 32), Some([7, 8, 6, 7]));
            assert_eq!(area_to_clear(pass, [0, 0, 64, 32], 64, 32), Some([0, 0, 64, 32]));
            assert_eq!(area_to_clear(pass, [8, 9, 0, 5], 64, 32), None);
        }
        assert_eq!(area_to_clear(PassTarget::Root, [8, 9, 4, 5], 64, 32), Some([8, 9, 4, 5]));
    }

    #[test]
    fn a_mask_pass_is_reused_only_inside_the_area_it_covered() {
        check_mask_reuse(software::SoftwareBackend::new());
    }

    #[cfg(all(target_os = "windows", feature = "gpu-d3d11"))]
    #[test]
    fn d3d11_a_mask_pass_is_reused_only_inside_the_area_it_covered() {
        check_mask_reuse(d3d11::D3d11Backend::new(0, 0).unwrap());
    }

    /// Backends have always had the canvas positions, a scale and an offset for a rig that is not turned. As long as they
    /// still do, they draw the same bytes as before rigs could be turned.
    #[test]
    fn a_rig_that_is_not_turned_reaches_the_backend_in_canvas_pixels() {
        let mut gpu = GpuEngine::new(software::SoftwareBackend::new());
        let quad = |[x0, y0, x1, y1]: [f32; 4]| [x0, y0, x1, y0, x0, y1, x1, y1];
        let side = MASKED_FRAME;
        for grouped in [false, true] {
            let handle = masked_rig(&[CORNER, CENTER], grouped);
            for (scale, [x, y], supersampling) in [(1.5, [7.3, -3.1], 1), (-0.7, [80.3, 76.9], 2)] {
                let mut target = gpu.backend.create_target().unwrap();
                gpu.backend.ensure_target(&mut target, side, side, 0, supersampling).unwrap();
                let map = Affine::scale_and_offset(scale, x, y);
                assert!(gpu.draw_rig(&mut target, supersampling, &handle, &[], side, side, map));
                gpu.backend.destroy_target(target);

                let s = supersampling as f32;
                let mut drawn = vec![];
                for op in &gpu.ops {
                    if let LowOp::DrawTriangles { source: TriSource::Inline { pos_offset, pos_len, .. }, transform, .. } = op {
                        assert_eq!(*transform, [scale * s, x * s, scale * s, y * s]);
                        drawn.push(&gpu.frame_scratch.floats[*pos_offset..pos_offset + pos_len]);
                    }
                }
                let mask = quad([0.0, 0.0, side as f32, side as f32]);
                for positions in [mask, quad(CORNER), quad(CENTER)] {
                    assert!(drawn.contains(&&positions[..]), "{positions:?} not among {drawn:?}");
                }
            }
        }
    }

    /// The ways the mask of `masked_quads` goes out of effect while parameter 0 is at 0, below all keys.
    const OUT_OF_EFFECT: [(&str, fn(&mut crate::rig::Rig)); 4] = [
        ("its shape", |r| r.meshes[0].offsets = Some(crate::tests::grid(0, &[0.5, 1.0], vec![vec![0.0; 8]; 2]))),
        ("a deformer above it", |r| {
            let still = crate::tests::grid(0, &[0.5, 1.0], vec![crate::tests::pivot(0.0, 0.0, 0.0, 1.0); 2]);
            r.deformers.push(crate::tests::rotation("D", None, 0.0, still, false, false));
            r.meshes[0].parent = Some(0);
        }),
        ("a deformer above the one it hangs on", |r| {
            let still = crate::tests::pivot(0.0, 0.0, 0.0, 1.0);
            let keyed = crate::tests::grid(0, &[0.5, 1.0], vec![still; 2]);
            r.deformers.push(crate::tests::rotation("D", None, 0.0, keyed, false, false));
            r.deformers.push(crate::tests::rotation("E", Some(0), 0.0, crate::tests::single(still), false, false));
            r.meshes[0].parent = Some(1);
        }),
        ("its part", |r| {
            use crate::rig::*;
            let opaque = crate::tests::grid(0, &[0.5, 1.0], vec![ChannelValue::Scalar(1.0), ChannelValue::Scalar(1.0)]);
            r.parts.push(Part {
                id: "P".into(), name: "P".into(), visible: true, sketch: false, group_mode: 0, draw_order: 500,
                children: vec![Child::Mesh(0)], channels: vec![(Channel::Opacity, opaque)],
                composite: Composite {
                    blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false,
                    opacity: 1.0, multiply: [1.0; 3], screen: [0.0; 3],
                },
                shapes: vec![],
            });
        }),
    ];

    fn with_parameter(mut r: crate::rig::Rig) -> Handle {
        r.parameters = vec![crate::tests::parameter("T", 0.0, 1.0, 0.0)];
        r.transform_order = crate::rig::Rig::compute_transform_order(&r.deformers, &r.bones).unwrap();
        on_a_page(r)
    }

    fn set_parameter(handle: &mut Handle, value: f32) {
        unsafe {
            crate::ffi::p2l_set_parameter(handle, 0, value);
            crate::ffi::p2l_evaluate(handle);
        }
    }

    /// `p2l_render` and the GPU engine agree here in `check_masked_rig`; the counts say what both have to show.
    #[test]
    fn a_mask_out_of_effect_covers_nothing() {
        let mut gpu = GpuEngine::new(software::SoftwareBackend::new());
        let whole = 40 * 40;
        for (reason, disable) in OUT_OF_EFFECT {
            for (grouped, inverted) in [(false, false), (false, true), (true, false), (true, true)] {
                let mut r = masked_quads(&[CENTER], grouped, inverted);
                disable(&mut r);
                let mut handle = with_parameter(r);
                for (value, in_effect) in [(0.0, false), (1.0, true), (0.0, false)] {
                    set_parameter(&mut handle, value);
                    let (opaque, _) = check_masked_rig(&mut gpu, &mut handle, Affine::scale_and_offset(1.0, 0.0, 0.0));
                    let shown = if in_effect != inverted { whole } else { 0 };
                    assert_eq!(opaque, shown, "{reason} at {value}, grouped: {grouped}, inverted: {inverted}");
                }
            }
        }
    }

    #[test]
    fn a_mask_under_a_disabled_bone_covers_nothing() {
        use crate::rig::*;
        let mut gpu = GpuEngine::new(software::SoftwareBackend::new());
        for (enabled, shown) in [(true, 40 * 40), (false, 0)] {
            let mut r = masked_quads(&[CENTER], false, false);
            r.bones.push(Bone {
                id: "B".into(), name: "B".into(), parent: None, part: None, visible: true, enabled, flip_x: false, flip_y: false,
                rest_x: 0.0, rest_y: 0.0, rest_angle: 0.0, length: 10.0, pivot: None, shapes: vec![],
            });
            r.meshes[0].parent = Some(0);
            let (opaque, _) = check_masked_rig(&mut gpu, &mut with_parameter(r), Affine::scale_and_offset(1.0, 0.0, 0.0));
            assert_eq!(opaque, shown, "enabled: {enabled}");
        }
    }

    #[test]
    fn the_other_masks_still_cover_while_one_is_out_of_effect() {
        let mut gpu = GpuEngine::new(software::SoftwareBackend::new());
        for (reason, disable) in OUT_OF_EFFECT {
            let mut r = masked_quads(&[CENTER], false, false);
            let mut left_half = r.meshes[0].clone();
            left_half.id = "left".into();
            left_half.geometry.as_mut().unwrap().positions = vec![0.0, 0.0, 70.0, 0.0, 0.0, 100.0, 70.0, 100.0];
            r.meshes.push(left_half);
            r.meshes[1].masked_by = vec![0, 2];
            disable(&mut r);
            let mut handle = with_parameter(r);
            for (value, shown) in [(0.0, 20 * 40), (1.0, 40 * 40)] {
                set_parameter(&mut handle, value);
                let (opaque, _) = check_masked_rig(&mut gpu, &mut handle, Affine::scale_and_offset(1.0, 0.0, 0.0));
                assert_eq!(opaque, shown, "{reason} at {value}");
            }
        }
    }

    #[test]
    fn a_mask_is_drawn_again_in_the_next_frame() {
        let mut gpu = GpuEngine::new(software::SoftwareBackend::new());
        let handle = masked_rig(&[[-50.0, -50.0, 150.0, 150.0]], false);
        // The caller's page texture keeps its id, so both frames ask for the same masks and only the view moves.
        let page = [220u8, 80, 50, 255].repeat(16);
        let page = gpu.upload_texture(Some(&page), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR).unwrap();
        let side = MASKED_FRAME;
        let mut target = gpu.backend.create_target().unwrap();
        gpu.backend.ensure_target(&mut target, side, side, 0, 1).unwrap();
        for (offset, opaque) in [(0.0, 100 * 100), (30.0, 70 * 70)] {
            assert!(gpu.draw_rig(&mut target, 1, &handle, &[page], side, side, Affine::scale_and_offset(1.0, offset, offset)));
            let mut pixels = vec![0u8; (side * side * 4) as usize];
            assert!(gpu.backend.read_target_pixels(&mut target, side, side, &mut pixels));
            let got = pixels.chunks_exact(4).filter(|p| p[3] == 255).count();
            assert_eq!(got, opaque, "offset {offset}");
        }
    }

    #[test]
    fn cubism_add_over_transparent_preserves_premul_glow_across_cpu_and_gpu() {
        use crate::rig::*;
        let mut m = crate::tests::mesh("glow", None, vec![]);
        m.page = 0;
        m.blend = 1; // Cubism additive
        m.geometry = Some(Geometry {
            uvs: vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0],
            indices: vec![0, 2, 1, 1, 2, 3],
            positions: vec![0.0, 0.0, 16.0, 0.0, 0.0, 16.0, 16.0, 16.0],
        });
        let mut r = crate::tests::rig(vec![], vec![], vec![m]);
        r.canvas.width = 16.0;
        r.canvas.height = 16.0;
        r.textures = vec![Texture {
            kind: TextureKind::External,
            width: 4,
            height: 4,
            uri: "glow.png".into(),
            data: vec![],
        }];
        r.render.children.push(RenderNode::Mesh(0));
        let mut h = Handle::new(std::sync::Arc::new(crate::ffi::Model::new(r)));
        let glow_rgba = [220u8, 120, 60, 255].repeat(16);
        let mut cpu_premul = vec![0u8; 16 * 16 * 4];
        unsafe {
            crate::ffi::p2l_evaluate(&mut h);
            assert!(crate::ffi::p2l_render_texture(&mut h, 0, glow_rgba.as_ptr(), 4, 4));
            let tr = [1.0f32, 0.0, 0.0, 1.0, 0.0, 0.0];
            assert!(crate::ffi::p2l_render(&mut h, cpu_premul.as_mut_ptr(), 16, 16, tr.as_ptr(), 0));
        }
        let center = (8 * 16 + 8) * 4;
        assert_eq!(&cpu_premul[center..center + 4], &[220, 120, 60, 0]);

        for scale in [1u32, 2u32] {
            let mut gpu = GpuEngine::new(software::SoftwareBackend::new());
            let tid = gpu
                .upload_texture(Some(&glow_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR)
                .unwrap();
            let mut target = gpu.backend.create_target().unwrap();
            gpu.backend.ensure_target(&mut target, 16, 16, 0, scale).unwrap();
            assert!(gpu.draw_rig(&mut target, scale, &h, &[tid], 16, 16, Affine::scale_and_offset(1.0, 0.0, 0.0)));
            let mut sw_px = vec![0u8; 16 * 16 * 4];
            assert!(gpu.backend.read_target_pixels(&mut target, 16, 16, &mut sw_px));
            assert_eq!(&sw_px[center..center + 4], &[220, 120, 60, 0], "sw_gpu scale={scale}");
            gpu.backend.destroy_target(target);
        }

        #[cfg(all(target_os = "windows", feature = "gpu-d3d11"))]
        {
            let mut gpu = GpuEngine::new(d3d11::D3d11Backend::new(0, 0).unwrap());
            let tid = gpu
                .upload_texture(Some(&glow_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR)
                .unwrap();
            let mut target = gpu.backend.create_target().unwrap();
            gpu.backend.ensure_target(&mut target, 16, 16, 0, 1).unwrap();
            assert!(gpu.draw_rig(&mut target, 1, &h, &[tid], 16, 16, Affine::scale_and_offset(1.0, 0.0, 0.0)));
            let mut hw_px = vec![0u8; 16 * 16 * 4];
            assert!(gpu.backend.read_target_pixels(&mut target, 16, 16, &mut hw_px));
            assert_eq!(&hw_px[center..center + 4], &[220, 120, 60, 0], "d3d11 additive glow");
            gpu.backend.destroy_target(target);
        }
    }
}
