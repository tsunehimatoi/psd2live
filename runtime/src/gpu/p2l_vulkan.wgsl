// Unified Vulkan 1.1+ shader source for p2l-runtime (`gpu/vulkan.rs`).
// Compiled offline to validated SPIR-V 1.0 binaries under `runtime/src/gpu/spirv/*.spv`.
// Coordinate convention: Vulkan native NDC (X right [-1, +1], Y down [-1, +1], Z [0, 1]).

struct Uniforms {
    v0: vec4<f32>,
    v1: vec4<f32>,
    v2: vec4<f32>,
    v3: vec4<f32>,
    v4: vec4<f32>,
    i5: vec4<i32>,
    v6: vec4<f32>,
    v7: vec4<f32>,
    v8: vec4<f32>,
};

@group(0) @binding(0) var<uniform> u: Uniforms;
@group(0) @binding(1) var tex0: texture_2d<f32>;
@group(0) @binding(2) var tex1: texture_2d<f32>;
@group(0) @binding(3) var tex2: texture_2d<f32>;
@group(0) @binding(4) var samp0: sampler;
@group(0) @binding(5) var sampLinear: sampler;

struct MeshVSIn {
    @location(0) pos: vec2<f32>,
    @location(1) uv: vec2<f32>,
};

struct MeshVSOut {
    @builtin(position) pos: vec4<f32>,
    @location(0) uv: vec2<f32>,
    @location(1) raw_pos: vec2<f32>,
};

@vertex
fn p2l_mesh_vs(input: MeshVSIn) -> MeshVSOut {
    let tr = u.v0;
    let ts = u.v1.xy;
    let px = vec2<f32>(tr.x * input.pos.x + tr.y, tr.z * input.pos.y + tr.w);
    var o: MeshVSOut;
    o.pos = vec4<f32>(px.x / ts.x * 2.0 - 1.0, px.y / ts.y * 2.0 - 1.0, 0.0, 1.0);
    o.uv = input.uv;
    o.raw_pos = input.pos;
    return o;
}

@fragment
fn p2l_mesh_fs(input: MeshVSOut) -> @location(0) vec4<f32> {
    let shader_kind = u.i5.x;
    let flip_y = u.i5.y;
    if (shader_kind == 1) {
        return u.v2;
    }
    if (shader_kind == 2) {
        let a = textureSample(tex0, samp0, input.uv).a;
        if (a <= 0.0) {
            discard;
        }
        return vec4<f32>(0.0, 0.0, 0.0, a);
    }
    if (shader_kind == 3) {
        let art_a = textureSample(tex0, samp0, input.uv).a;
        let rp = vec3<f32>(input.raw_pos, 1.0);
        let p = vec3<f32>(dot(u.v6.xyz, rp), dot(u.v7.xyz, rp), dot(u.v8.xyz, rp));
        let pz_sign = select(-1.0, 1.0, p.z >= 0.0);
        var suv = p.xy / max(abs(p.z), 1e-6) * pz_sign;
        if (flip_y != 0) {
            suv.y = 1.0 - suv.y;
        }
        let ext = textureSample(tex2, sampLinear, clamp(suv, vec2<f32>(0.0), vec2<f32>(1.0)));
        if (art_a <= 0.001 || ext.a <= 0.0) {
            discard;
        }
        var rgb = ext.rgb * u.v3.xyz;
        rgb = rgb + u.v4.xyz * (ext.a - rgb);
        var scale = art_a * u.v3.w;
        let mm = i32(u.v4.w + 0.5);
        if (mm >= 1) {
            let m = textureLoad(tex1, vec2<i32>(input.pos.xy), 0).a;
            scale = scale * select(m, 1.0 - m, mm == 2);
        }
        if (scale <= 0.0) {
            discard;
        }
        return vec4<f32>(rgb * scale, ext.a * scale);
    }
    let c = textureSample(tex0, samp0, input.uv);
    if (c.a <= 0.0) {
        discard;
    }
    var rgb = c.rgb * u.v3.xyz;
    rgb = rgb + u.v4.xyz * (c.a - rgb);
    var scale = u.v3.w;
    let mm = i32(u.v4.w + 0.5);
    if (mm >= 1) {
        let m = textureLoad(tex1, vec2<i32>(input.pos.xy), 0).a;
        scale = scale * select(m, 1.0 - m, mm == 2);
    }
    if (scale <= 0.0) {
        discard;
    }
    return vec4<f32>(rgb * scale, c.a * scale);
}

struct FullOut {
    @builtin(position) pos: vec4<f32>,
};

@vertex
fn p2l_fullscreen_vs(@builtin(vertex_index) vid: u32) -> FullOut {
    let corner = vec2<f32>(f32((vid << 1u) & 2u), f32(vid & 2u));
    var o: FullOut;
    o.pos = vec4<f32>(corner.x * 2.0 - 1.0, corner.y * 2.0 - 1.0, 0.0, 1.0);
    return o;
}

fn lum3(c: vec3<f32>) -> f32 {
    return 0.3 * c.r + 0.59 * c.g + 0.11 * c.b;
}

fn clipColor3(c_in: vec3<f32>) -> vec3<f32> {
    var c = c_in;
    let l = lum3(c);
    let n = min(c.r, min(c.g, c.b));
    let x = max(c.r, max(c.g, c.b));
    if (n < 0.0) {
        c = vec3<f32>(l) + (c - vec3<f32>(l)) * l / (l - n);
    }
    if (x > 1.0) {
        c = vec3<f32>(l) + (c - vec3<f32>(l)) * (1.0 - l) / (x - l);
    }
    return c;
}

fn setLum3(c: vec3<f32>, l: f32) -> vec3<f32> {
    return clipColor3(c + vec3<f32>(l - lum3(c)));
}

fn sat3(c: vec3<f32>) -> f32 {
    return max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
}

fn setSat3(c: vec3<f32>, s: f32) -> vec3<f32> {
    let mn = min(c.r, min(c.g, c.b));
    let mx = max(c.r, max(c.g, c.b));
    if (mx > mn) {
        return (c - vec3<f32>(mn)) * s / (mx - mn);
    }
    return vec3<f32>(0.0);
}

fn hardLightChannel(base: f32, selector: f32) -> f32 {
    let doubled = 2.0 * selector - 1.0;
    if (selector <= 0.5) {
        return 2.0 * selector * base;
    }
    return base + doubled - base * doubled;
}

fn softLightD(x: f32) -> f32 {
    if (x <= 0.25) {
        return ((16.0 * x - 12.0) * x + 4.0) * x;
    }
    return sqrt(x);
}

fn blendChannel(colorMode: i32, b: f32, s: f32) -> f32 {
    if (colorMode == 1 || colorMode == 3 || colorMode == 4) {
        return min(1.0, b + s);
    }
    if (colorMode == 2 || colorMode == 6) {
        return b * s;
    }
    if (colorMode == 5) {
        return min(b, s);
    }
    if (colorMode == 7) {
        if (b >= 1.0) {
            return 1.0;
        }
        if (s <= 0.0) {
            return 0.0;
        }
        return 1.0 - min(1.0, (1.0 - b) / s);
    }
    if (colorMode == 8) {
        return max(0.0, b + s - 1.0);
    }
    if (colorMode == 9) {
        return max(b, s);
    }
    if (colorMode == 10) {
        return b + s - b * s;
    }
    if (colorMode == 11) {
        if (b <= 0.0) {
            return 0.0;
        }
        if (s >= 1.0) {
            return 1.0;
        }
        return min(1.0, b / (1.0 - s));
    }
    if (colorMode == 12) {
        return hardLightChannel(s, b);
    }
    if (colorMode == 13) {
        if (s <= 0.5) {
            return b - (1.0 - 2.0 * s) * b * (1.0 - b);
        }
        return b + (2.0 * s - 1.0) * (softLightD(b) - b);
    }
    if (colorMode == 14) {
        return hardLightChannel(b, s);
    }
    if (colorMode == 15) {
        return clamp(b + 2.0 * s - 1.0, 0.0, 1.0);
    }
    return s;
}

fn blendColor3(colorMode: i32, Cb: vec3<f32>, Cs: vec3<f32>) -> vec3<f32> {
    if (colorMode == 16) {
        return setLum3(setSat3(Cs, sat3(Cb)), lum3(Cb));
    }
    if (colorMode == 17) {
        return setLum3(Cs, lum3(Cb));
    }
    return vec3<f32>(
        blendChannel(colorMode, Cb.r, Cs.r),
        blendChannel(colorMode, Cb.g, Cs.g),
        blendChannel(colorMode, Cb.b, Cs.b),
    );
}

@fragment
fn p2l_composite_fs(input: FullOut) -> @location(0) vec4<f32> {
    let modes = bitcast<vec4<i32>>(u.v0);
    let color_mode = modes.x;
    let alpha_mode = modes.y;
    let use_mask = modes.z;
    let invert_mask = modes.w;
    let mult_col = u.v1.xyz;
    let opacity = u.v1.w;
    let scr_col = u.v2.xyz;

    let px = vec2<i32>(input.pos.xy);
    var layer = textureLoad(tex0, px, 0);
    var layerScale = opacity;
    if (use_mask != 0) {
        let cov = textureLoad(tex2, px, 0).a;
        layerScale = layerScale * select(cov, 1.0 - cov, invert_mask != 0);
    }
    layer = layer * layerScale;
    if (layer.a <= 0.0) {
        discard;
    }
    let dest = textureLoad(tex1, px, 0);
    let srcA = layer.a;
    let dstA = dest.a;
    var Cs = vec3<f32>(0.0);
    if (srcA > 0.0) {
        Cs = clamp(layer.rgb / srcA, vec3<f32>(0.0), vec3<f32>(1.0));
    }
    Cs = Cs * mult_col;
    Cs = Cs + scr_col - Cs * scr_col;
    var Cb = vec3<f32>(0.0);
    if (dstA > 0.0) {
        Cb = clamp(dest.rgb / dstA, vec3<f32>(0.0), vec3<f32>(1.0));
    }
    var outColor: vec4<f32>;
    if (color_mode == 1 || color_mode == 2 || (alpha_mode == 0 && color_mode == 0)) {
        let srcPremul = Cs * srcA;
        if (color_mode == 0) {
            outColor = vec4<f32>(srcPremul + dest.rgb * (1.0 - srcA), srcA + dstA * (1.0 - srcA));
        } else if (color_mode == 1) {
            outColor = vec4<f32>(srcPremul + dest.rgb, dstA);
        } else {
            outColor = vec4<f32>(srcPremul * dest.rgb + dest.rgb * (1.0 - srcA), dstA);
        }
    } else {
        var p0 = srcA * dstA;
        if (alpha_mode == 3) {
            p0 = min(srcA, dstA);
        } else if (alpha_mode == 4) {
            p0 = max(srcA + dstA - 1.0, 0.0);
        }
        var w = 0.0;
        if (srcA > 0.0) {
            w = p0 / srcA;
        }
        let mixed = (1.0 - w) * Cs + w * blendColor3(color_mode, Cb, Cs);
        var Fa = 1.0;
        var Fb = 1.0 - srcA;
        if (alpha_mode == 1) {
            Fa = dstA;
            Fb = 1.0 - srcA;
        } else if (alpha_mode == 2) {
            Fa = 0.0;
            Fb = 1.0 - srcA;
        } else if (alpha_mode == 3) {
            Fa = 1.0;
            if (dstA <= 0.0 || srcA >= dstA) {
                Fb = 0.0;
            } else {
                Fb = 1.0 - srcA / dstA;
            }
        } else if (alpha_mode == 4) {
            Fa = 1.0;
            if (dstA <= 0.0) {
                Fb = 0.0;
            } else {
                Fb = min(1.0, (1.0 - srcA) / dstA);
            }
        }
        outColor = vec4<f32>(srcA * Fa * mixed + dstA * Fb * Cb, srcA * Fa + dstA * Fb);
    }
    return clamp(outColor, vec4<f32>(0.0), vec4<f32>(1.0));
}

struct LineVSIn {
    @location(0) seg: vec4<f32>,
    @builtin(vertex_index) vid: u32,
};

struct LineVSOut {
    @builtin(position) pos: vec4<f32>,
    @location(0) across: f32,
};

@vertex
fn p2l_line_vs(input: LineVSIn) -> LineVSOut {
    let tr = u.v0;
    let ts = u.v1.xy;
    let width_px = u.v1.z;
    let corner = vec2<f32>(f32(input.vid & 1u), select(-1.0, 1.0, input.vid >= 2u));
    let pa = vec2<f32>(tr.x * input.seg.x + tr.y, tr.z * input.seg.y + tr.w);
    let pb = vec2<f32>(tr.x * input.seg.z + tr.y, tr.z * input.seg.w + tr.w);
    let along = pb - pa;
    let span = max(length(along), 1e-4);
    let dir = along / span;
    let normal = vec2<f32>(-dir.y, dir.x);
    let reach = width_px * 0.5 + 1.0;
    let p = mix(pa, pb, corner.x) + normal * (corner.y * reach) + dir * ((corner.x * 2.0 - 1.0) * 0.5);
    var o: LineVSOut;
    o.across = corner.y * reach;
    o.pos = vec4<f32>(p.x / ts.x * 2.0 - 1.0, p.y / ts.y * 2.0 - 1.0, 0.0, 1.0);
    return o;
}

@fragment
fn p2l_line_fs(input: LineVSOut) -> @location(0) vec4<f32> {
    let width_px = u.v1.z;
    let once_flag = u.v1.w;
    let cov = clamp(width_px * 0.5 + 0.5 - abs(input.across), 0.0, 1.0);
    if (cov <= 0.0 || (once_flag > 0.0 && cov < 0.5)) {
        discard;
    }
    return u.v2 * cov;
}

struct PointVSIn {
    @location(0) center: vec2<f32>,
    @builtin(vertex_index) vid: u32,
};

struct PointVSOut {
    @builtin(position) pos: vec4<f32>,
    @location(0) offset: vec2<f32>,
};

@vertex
fn p2l_point_vs(input: PointVSIn) -> PointVSOut {
    let tr = u.v0;
    let ts = u.v1.xy;
    let radius_px = u.v1.z;
    let corner = vec2<f32>(f32(input.vid & 1u), f32((input.vid >> 1u) & 1u));
    let pc = vec2<f32>(tr.x * input.center.x + tr.y, tr.z * input.center.y + tr.w);
    let extent = radius_px + 1.0;
    let off = (corner * 2.0 - 1.0) * extent;
    let p = pc + off;
    var o: PointVSOut;
    o.offset = off;
    o.pos = vec4<f32>(p.x / ts.x * 2.0 - 1.0, p.y / ts.y * 2.0 - 1.0, 0.0, 1.0);
    return o;
}

@fragment
fn p2l_point_fs(input: PointVSOut) -> @location(0) vec4<f32> {
    let radius_px = u.v1.z;
    let ring_px = u.v1.w;
    let once_flag = u.v4.x;
    let d = length(input.offset);
    let outside = clamp(d - radius_px + 0.5, 0.0, 1.0);
    var inside = 0.0;
    if (ring_px > 0.0) {
        inside = clamp(d - (radius_px - ring_px) + 0.5, 0.0, 1.0);
    }
    let col = mix(u.v2, u.v3, inside);
    let cov = 1.0 - outside;
    if (cov <= 0.0 || (once_flag > 0.0 && cov < 0.5)) {
        discard;
    }
    return col * cov;
}

@fragment
fn p2l_downsample_fs(input: FullOut) -> @location(0) vec4<f32> {
    let uv = (floor(input.pos.xy) * 2.0 + 1.0) * u.v0.xy;
    return textureSample(tex0, sampLinear, uv);
}
