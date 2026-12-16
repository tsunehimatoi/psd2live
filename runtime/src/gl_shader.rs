//! Portable OpenGL 3.3 Core & OpenGL ES 3.0 / ANGLE shader sources for zero-GC embedded rendering
//! and dual-channel perspective dynamic surface compositing (original hand-drawn alpha mask +
//! external video/UI texture with premultiplied alpha output).

/// Target OpenGL shader profiles.
pub const GL_PROFILE_CORE_330: i32 = 0;
pub const GL_PROFILE_ES_300: i32 = 1;

/// Built-in shader stages.
pub const SHADER_MESH_VS: i32 = 0;
pub const SHADER_MESH_FS: i32 = 1;
pub const SHADER_SURFACE_FS: i32 = 2;
pub const SHADER_MASK_FS: i32 = 3;

const MESH_VS_CORE: &str = concat!(
    "#version 330 core\n",
    "layout(location = 0) in vec2 a_pos;\n",
    "layout(location = 1) in vec2 a_uv;\n",
    "uniform mat4 u_mvp;\n",
    "out vec2 v_uv;\n",
    "out vec2 v_canvas_pos;\n",
    "void main() {\n",
    "    v_uv = a_uv;\n",
    "    v_canvas_pos = a_pos;\n",
    "    gl_Position = u_mvp * vec4(a_pos, 0.0, 1.0);\n",
    "}\n\0"
);

const MESH_VS_ES: &str = concat!(
    "#version 300 es\n",
    "precision highp float;\n",
    "layout(location = 0) in vec2 a_pos;\n",
    "layout(location = 1) in vec2 a_uv;\n",
    "uniform mat4 u_mvp;\n",
    "out vec2 v_uv;\n",
    "out vec2 v_canvas_pos;\n",
    "void main() {\n",
    "    v_uv = a_uv;\n",
    "    v_canvas_pos = a_pos;\n",
    "    gl_Position = u_mvp * vec4(a_pos, 0.0, 1.0);\n",
    "}\n\0"
);

const MESH_FS_CORE: &str = concat!(
    "#version 330 core\n",
    "in vec2 v_uv;\n",
    "uniform sampler2D u_tex;\n",
    "uniform sampler2D u_mask;\n",
    "uniform vec3 u_multiply;\n",
    "uniform vec3 u_screen;\n",
    "uniform float u_opacity;\n",
    "uniform int u_use_mask;\n",
    "uniform int u_invert_mask;\n",
    "uniform vec2 u_viewport_inv;\n",
    "out vec4 o_color;\n",
    "void main() {\n",
    "    vec4 texel = texture(u_tex, v_uv);\n",
    "    vec3 rgb = texel.rgb * u_multiply;\n",
    "    rgb = rgb + u_screen - rgb * u_screen;\n",
    "    float k = 1.0;\n",
    "    if (u_use_mask != 0) {\n",
    "        float m = texture(u_mask, gl_FragCoord.xy * u_viewport_inv).a;\n",
    "        k = (u_invert_mask != 0) ? (1.0 - m) : m;\n",
    "    }\n",
    "    float a = texel.a * u_opacity * k;\n",
    "    o_color = vec4(rgb * a, a);\n",
    "}\n\0"
);

const MESH_FS_ES: &str = concat!(
    "#version 300 es\n",
    "precision highp float;\n",
    "in vec2 v_uv;\n",
    "uniform sampler2D u_tex;\n",
    "uniform sampler2D u_mask;\n",
    "uniform vec3 u_multiply;\n",
    "uniform vec3 u_screen;\n",
    "uniform float u_opacity;\n",
    "uniform int u_use_mask;\n",
    "uniform int u_invert_mask;\n",
    "uniform vec2 u_viewport_inv;\n",
    "out vec4 o_color;\n",
    "void main() {\n",
    "    vec4 texel = texture(u_tex, v_uv);\n",
    "    vec3 rgb = texel.rgb * u_multiply;\n",
    "    rgb = rgb + u_screen - rgb * u_screen;\n",
    "    float k = 1.0;\n",
    "    if (u_use_mask != 0) {\n",
    "        float m = texture(u_mask, gl_FragCoord.xy * u_viewport_inv).a;\n",
    "        k = (u_invert_mask != 0) ? (1.0 - m) : m;\n",
    "    }\n",
    "    float a = texel.a * u_opacity * k;\n",
    "    o_color = vec4(rgb * a, a);\n",
    "}\n\0"
);

/// Dual-channel perspective surface fragment shader:
/// Samples original ArtMesh alpha (preserving hand-drawn rounded corners & anti-aliasing)
/// combined with external video/UI texture via exact inverse homography `u_homography_inv`.
const SURFACE_FS_CORE: &str = concat!(
    "#version 330 core\n",
    "in vec2 v_uv;\n",
    "in vec2 v_canvas_pos;\n",
    "uniform sampler2D u_tex;\n",
    "uniform sampler2D u_surface_tex;\n",
    "uniform mat3 u_homography_inv;\n",
    "uniform int u_surface_flip_y;\n",
    "uniform vec3 u_multiply;\n",
    "uniform vec3 u_screen;\n",
    "uniform float u_opacity;\n",
    "out vec4 o_color;\n",
    "void main() {\n",
    "    float art_alpha = texture(u_tex, v_uv).a;\n",
    "    if (art_alpha <= 0.001) discard;\n",
    "    vec3 p = u_homography_inv * vec3(v_canvas_pos, 1.0);\n",
    "    vec2 suv = p.xy / max(abs(p.z), 1e-6) * sign(p.z);\n",
    "    if (u_surface_flip_y != 0) suv.y = 1.0 - suv.y;\n",
    "    vec4 ext = texture(u_surface_tex, clamp(suv, 0.0, 1.0));\n",
    "    vec3 rgb = ext.rgb * u_multiply;\n",
    "    rgb = rgb + u_screen - rgb * u_screen;\n",
    "    float a = art_alpha * ext.a * u_opacity;\n",
    "    o_color = vec4(rgb * a, a);\n",
    "}\n\0"
);

const SURFACE_FS_ES: &str = concat!(
    "#version 300 es\n",
    "precision highp float;\n",
    "in vec2 v_uv;\n",
    "in vec2 v_canvas_pos;\n",
    "uniform sampler2D u_tex;\n",
    "uniform sampler2D u_surface_tex;\n",
    "uniform mat3 u_homography_inv;\n",
    "uniform int u_surface_flip_y;\n",
    "uniform vec3 u_multiply;\n",
    "uniform vec3 u_screen;\n",
    "uniform float u_opacity;\n",
    "out vec4 o_color;\n",
    "void main() {\n",
    "    float art_alpha = texture(u_tex, v_uv).a;\n",
    "    if (art_alpha <= 0.001) discard;\n",
    "    vec3 p = u_homography_inv * vec3(v_canvas_pos, 1.0);\n",
    "    vec2 suv = p.xy / max(abs(p.z), 1e-6) * sign(p.z);\n",
    "    if (u_surface_flip_y != 0) suv.y = 1.0 - suv.y;\n",
    "    vec4 ext = texture(u_surface_tex, clamp(suv, 0.0, 1.0));\n",
    "    vec3 rgb = ext.rgb * u_multiply;\n",
    "    rgb = rgb + u_screen - rgb * u_screen;\n",
    "    float a = art_alpha * ext.a * u_opacity;\n",
    "    o_color = vec4(rgb * a, a);\n",
    "}\n\0"
);

const MASK_FS_CORE: &str = concat!(
    "#version 330 core\n",
    "in vec2 v_uv;\n",
    "uniform sampler2D u_tex;\n",
    "out vec4 o_color;\n",
    "void main() {\n",
    "    float a = texture(u_tex, v_uv).a;\n",
    "    o_color = vec4(0.0, 0.0, 0.0, a);\n",
    "}\n\0"
);

const MASK_FS_ES: &str = concat!(
    "#version 300 es\n",
    "precision highp float;\n",
    "in vec2 v_uv;\n",
    "uniform sampler2D u_tex;\n",
    "out vec4 o_color;\n",
    "void main() {\n",
    "    float a = texture(u_tex, v_uv).a;\n",
    "    o_color = vec4(0.0, 0.0, 0.0, a);\n",
    "}\n\0"
);

/// Returns a null-terminated static GLSL shader source for the given [profile] and [kind].
pub fn shader_source(profile: i32, kind: i32) -> Option<&'static str> {
    match (profile, kind) {
        (GL_PROFILE_CORE_330, SHADER_MESH_VS) => Some(MESH_VS_CORE),
        (GL_PROFILE_ES_300, SHADER_MESH_VS) => Some(MESH_VS_ES),
        (GL_PROFILE_CORE_330, SHADER_MESH_FS) => Some(MESH_FS_CORE),
        (GL_PROFILE_ES_300, SHADER_MESH_FS) => Some(MESH_FS_ES),
        (GL_PROFILE_CORE_330, SHADER_SURFACE_FS) => Some(SURFACE_FS_CORE),
        (GL_PROFILE_ES_300, SHADER_SURFACE_FS) => Some(SURFACE_FS_ES),
        (GL_PROFILE_CORE_330, SHADER_MASK_FS) => Some(MASK_FS_CORE),
        (GL_PROFILE_ES_300, SHADER_MASK_FS) => Some(MASK_FS_ES),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn core_and_es300_shaders_are_valid_c_strings() {
        for profile in [GL_PROFILE_CORE_330, GL_PROFILE_ES_300] {
            for kind in [SHADER_MESH_VS, SHADER_MESH_FS, SHADER_SURFACE_FS, SHADER_MASK_FS] {
                let src = shader_source(profile, kind).expect("shader must exist");
                assert!(src.ends_with('\0'));
                if profile == GL_PROFILE_CORE_330 {
                    assert!(src.starts_with("#version 330 core\n"));
                } else {
                    assert!(src.starts_with("#version 300 es\nprecision highp float;\n"));
                }
            }
        }
    }
}
