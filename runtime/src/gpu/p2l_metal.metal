#include <metal_stdlib>
using namespace metal;

struct MeshUniforms {
    float4 transform;
    float2 target_size;
    float2 _pad0;
    float4 solid_rgba;
    float4 mult_opacity;
    float4 screen_flags;
    int shader_kind;
    int flip_y;
    int _pad1;
    int _pad2;
    float4 homog_row0;
    float4 homog_row1;
    float4 homog_row2;
};

struct MeshVaryings {
    float4 pos [[position]];
    float2 uv;
    float2 raw_pos;
};

vertex MeshVaryings p2l_mesh_vs(
    uint vid [[vertex_id]],
    const device float2* positions [[buffer(0)]],
    const device float2* uvs [[buffer(1)]],
    constant MeshUniforms& u [[buffer(2)]]
) {
    float2 raw = positions[vid];
    float2 px = float2(u.transform.x * raw.x + u.transform.y, u.transform.z * raw.y + u.transform.w);
    MeshVaryings out;
    out.pos = float4(px.x / u.target_size.x * 2.0 - 1.0, 1.0 - px.y / u.target_size.y * 2.0, 0.0, 1.0);
    out.uv = uvs[vid];
    out.raw_pos = raw;
    return out;
}

fragment float4 p2l_mesh_fs(
    MeshVaryings in [[stage_in]],
    constant MeshUniforms& u [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    texture2d<float> maskTex [[texture(1)]],
    texture2d<float> surfTex [[texture(2)]],
    sampler samp0 [[sampler(0)]],
    sampler sampLinear [[sampler(1)]]
) {
    if (u.shader_kind == 1) {
        return u.solid_rgba;
    }
    if (u.shader_kind == 2) {
        float a = tex0.sample(samp0, in.uv).a;
        if (a <= 0.0) discard_fragment();
        return float4(0.0, 0.0, 0.0, a);
    }
    if (u.shader_kind == 3) {
        float art_a = tex0.sample(samp0, in.uv).a;
        if (art_a <= 0.001) discard_fragment();
        float3 p = float3(
            dot(u.homog_row0.xyz, float3(in.raw_pos, 1.0)),
            dot(u.homog_row1.xyz, float3(in.raw_pos, 1.0)),
            dot(u.homog_row2.xyz, float3(in.raw_pos, 1.0))
        );
        if (abs(p.z) < 1e-6) discard_fragment();
        float2 suv = p.xy / p.z;
        if (u.flip_y != 0) suv.y = 1.0 - suv.y;
        float4 ext = surfTex.sample(sampLinear, clamp(suv, 0.0, 1.0));
        if (ext.a <= 0.0) discard_fragment();
        float3 rgb = ext.rgb * u.mult_opacity.xyz;
        rgb += u.screen_flags.xyz * (ext.a - rgb);
        float scale = art_a * u.mult_opacity.w;
        int mm = int(u.screen_flags.w + 0.5);
        if (mm >= 1) {
            uint2 mpx = uint2(in.pos.xy);
            float m = (mpx.x < maskTex.get_width() && mpx.y < maskTex.get_height())
                ? maskTex.read(mpx).a
                : 0.0;
            scale *= (mm == 2) ? (1.0 - m) : m;
        }
        if (scale <= 0.0) discard_fragment();
        return float4(rgb * scale, ext.a * scale);
    }
    float4 c = tex0.sample(samp0, in.uv);
    if (c.a <= 0.0) discard_fragment();
    float3 rgb = c.rgb * u.mult_opacity.xyz;
    rgb += u.screen_flags.xyz * (c.a - rgb);
    float scale = u.mult_opacity.w;
    int mm = int(u.screen_flags.w + 0.5);
    if (mm >= 1) {
        uint2 mpx = uint2(in.pos.xy);
        float m = (mpx.x < maskTex.get_width() && mpx.y < maskTex.get_height())
            ? maskTex.read(mpx).a
            : 0.0;
        scale *= (mm == 2) ? (1.0 - m) : m;
    }
    if (scale <= 0.0) discard_fragment();
    return float4(rgb * scale, c.a * scale);
}

struct CompositeUniforms {
    int color_mode;
    int alpha_mode;
    int use_mask;
    int invert_mask;
    float4 mult_opacity;
    float4 screen_pad;
};

struct FullscreenVaryings {
    float4 pos [[position]];
};

vertex FullscreenVaryings p2l_fullscreen_vs(uint vid [[vertex_id]]) {
    float2 corner = float2(float((vid << 1) & 2), float(vid & 2));
    FullscreenVaryings out;
    out.pos = float4(corner.x * 2.0 - 1.0, 1.0 - corner.y * 2.0, 0.0, 1.0);
    return out;
}

static float lum3(float3 c) { return 0.3 * c.r + 0.59 * c.g + 0.11 * c.b; }
static float3 clipColor3(float3 c) {
    float l = lum3(c);
    float n = min(c.r, min(c.g, c.b));
    float x = max(c.r, max(c.g, c.b));
    if (n < 0.0) c = l + (c - l) * l / (l - n);
    if (x > 1.0) c = l + (c - l) * (1.0 - l) / (x - l);
    return c;
}
static float3 setLum3(float3 c, float l) { return clipColor3(c + (l - lum3(c))); }
static float sat3(float3 c) { return max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b)); }
static float3 setSat3(float3 c, float s) {
    float mn = min(c.r, min(c.g, c.b));
    float mx = max(c.r, max(c.g, c.b));
    return (mx > mn) ? (c - mn) * s / (mx - mn) : float3(0.0);
}
static float hardLightChannel(float base, float selector) {
    float doubled = 2.0 * selector - 1.0;
    return (selector <= 0.5) ? 2.0 * selector * base : base + doubled - base * doubled;
}
static float softLightD(float x) {
    return (x <= 0.25) ? ((16.0 * x - 12.0) * x + 4.0) * x : sqrt(x);
}
static float blendChannel(int colorMode, float b, float s) {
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
static float3 blendColor3(int colorMode, float3 Cb, float3 Cs) {
    if (colorMode == 16) return setLum3(setSat3(Cs, sat3(Cb)), lum3(Cb));
    if (colorMode == 17) return setLum3(Cs, lum3(Cb));
    return float3(blendChannel(colorMode, Cb.r, Cs.r), blendChannel(colorMode, Cb.g, Cs.g), blendChannel(colorMode, Cb.b, Cs.b));
}

fragment float4 p2l_composite_fs(
    FullscreenVaryings in [[stage_in]],
    constant CompositeUniforms& u [[buffer(0)]],
    texture2d<float> layerTex [[texture(0)]],
    texture2d<float> destTex [[texture(1)]],
    texture2d<float> maskTex [[texture(2)]]
) {
    uint2 px = uint2(in.pos.xy);
    if (px.x >= layerTex.get_width() || px.y >= layerTex.get_height()) discard_fragment();
    float4 layer = layerTex.read(px);
    float layerScale = u.mult_opacity.w;
    if (u.use_mask != 0) {
        float cov = (px.x < maskTex.get_width() && px.y < maskTex.get_height())
            ? maskTex.read(px).a
            : 0.0;
        layerScale *= (u.invert_mask != 0) ? (1.0 - cov) : cov;
    }
    layer *= layerScale;
    if (layer.a <= 0.0) discard_fragment();
    float4 dest = (px.x < destTex.get_width() && px.y < destTex.get_height())
        ? destTex.read(px)
        : float4(0.0);
    float srcA = layer.a;
    float dstA = dest.a;
    float3 Cs = (srcA > 0.0) ? clamp(layer.rgb / srcA, 0.0, 1.0) : float3(0.0);
    Cs = Cs * u.mult_opacity.xyz;
    Cs = Cs + u.screen_pad.xyz - Cs * u.screen_pad.xyz;
    float3 Cb = (dstA > 0.0) ? clamp(dest.rgb / dstA, 0.0, 1.0) : float3(0.0);
    float4 outColor;
    if (u.color_mode == 1 || u.color_mode == 2 || (u.alpha_mode == 0 && u.color_mode == 0)) {
        float3 srcPremul = Cs * srcA;
        if (u.color_mode == 0) {
            outColor = float4(srcPremul + dest.rgb * (1.0 - srcA), srcA + dstA * (1.0 - srcA));
        } else if (u.color_mode == 1) {
            outColor = float4(srcPremul + dest.rgb, dstA);
        } else {
            outColor = float4(srcPremul * dest.rgb + dest.rgb * (1.0 - srcA), dstA);
        }
    } else {
        float p0 = srcA * dstA;
        if (u.alpha_mode == 3) p0 = min(srcA, dstA);
        else if (u.alpha_mode == 4) p0 = max(srcA + dstA - 1.0, 0.0);
        float w = (srcA > 0.0) ? p0 / srcA : 0.0;
        float3 mixed = (1.0 - w) * Cs + w * blendColor3(u.color_mode, Cb, Cs);
        float Fa = 1.0;
        float Fb = 1.0 - srcA;
        if (u.alpha_mode == 1) { Fa = dstA; Fb = 1.0 - srcA; }
        else if (u.alpha_mode == 2) { Fa = 0.0; Fb = 1.0 - srcA; }
        else if (u.alpha_mode == 3) { Fa = 1.0; Fb = (dstA <= 0.0 || srcA >= dstA) ? 0.0 : 1.0 - srcA / dstA; }
        else if (u.alpha_mode == 4) { Fa = 1.0; Fb = (dstA <= 0.0) ? 0.0 : min(1.0, (1.0 - srcA) / dstA); }
        outColor = float4(srcA * Fa * mixed + dstA * Fb * Cb, srcA * Fa + dstA * Fb);
    }
    return clamp(outColor, 0.0, 1.0);
}

struct LineUniforms {
    float4 transform;
    float2 target_size;
    float width_px;
    float once_flag;
    float4 color_premul;
};

struct LineVaryings {
    float4 pos [[position]];
    float across;
};

vertex LineVaryings p2l_line_vs(
    uint vid [[vertex_id]],
    uint iid [[instance_id]],
    const device float4* segments [[buffer(0)]],
    constant LineUniforms& u [[buffer(1)]]
) {
    float2 corner = float2(float(vid & 1), (vid >= 2) ? 1.0 : -1.0);
    float4 seg = segments[iid];
    float2 pa = float2(u.transform.x * seg.x + u.transform.y, u.transform.z * seg.y + u.transform.w);
    float2 pb = float2(u.transform.x * seg.z + u.transform.y, u.transform.z * seg.w + u.transform.w);
    float2 along = pb - pa;
    float span = max(length(along), 1e-4);
    float2 dir = along / span;
    float2 normal = float2(-dir.y, dir.x);
    float reach = u.width_px * 0.5 + 1.0;
    float2 p = mix(pa, pb, corner.x) + normal * (corner.y * reach) + dir * ((corner.x * 2.0 - 1.0) * 0.5);
    LineVaryings out;
    out.across = corner.y * reach;
    out.pos = float4(p.x / u.target_size.x * 2.0 - 1.0, 1.0 - p.y / u.target_size.y * 2.0, 0.0, 1.0);
    return out;
}

fragment float4 p2l_line_fs(
    LineVaryings in [[stage_in]],
    constant LineUniforms& u [[buffer(1)]]
) {
    float cov = clamp(u.width_px * 0.5 + 0.5 - abs(in.across), 0.0, 1.0);
    if (cov <= 0.0 || (u.once_flag > 0.0 && cov < 0.5)) discard_fragment();
    return u.color_premul * cov;
}

struct PointUniforms {
    float4 transform;
    float2 target_size;
    float radius_px;
    float ring_px;
    float4 fill_premul;
    float4 stroke_premul;
    float once_flag;
    float _pad0;
    float _pad1;
    float _pad2;
};

struct PointVaryings {
    float4 pos [[position]];
    float2 offset;
};

vertex PointVaryings p2l_point_vs(
    uint vid [[vertex_id]],
    uint iid [[instance_id]],
    const device float2* centers [[buffer(0)]],
    constant PointUniforms& u [[buffer(1)]]
) {
    float2 corner = float2(float(vid & 1), float((vid >> 1) & 1));
    float2 c = centers[iid];
    float2 pc = float2(u.transform.x * c.x + u.transform.y, u.transform.z * c.y + u.transform.w);
    float extent = u.radius_px + 1.0;
    float2 off = (corner * 2.0 - 1.0) * extent;
    float2 p = pc + off;
    PointVaryings out;
    out.offset = off;
    out.pos = float4(p.x / u.target_size.x * 2.0 - 1.0, 1.0 - p.y / u.target_size.y * 2.0, 0.0, 1.0);
    return out;
}

fragment float4 p2l_point_fs(
    PointVaryings in [[stage_in]],
    constant PointUniforms& u [[buffer(1)]]
) {
    float d = length(in.offset);
    float outside = clamp(d - u.radius_px + 0.5, 0.0, 1.0);
    float inside = (u.ring_px > 0.0) ? clamp(d - (u.radius_px - u.ring_px) + 0.5, 0.0, 1.0) : 0.0;
    float4 col = mix(u.fill_premul, u.stroke_premul, inside);
    float cov = 1.0 - outside;
    if (cov <= 0.0 || (u.once_flag > 0.0 && cov < 0.5)) discard_fragment();
    return col * cov;
}

struct DownsampleUniforms {
    float2 inv_src_size;
    float2 _pad;
};

fragment float4 p2l_downsample_fs(
    FullscreenVaryings in [[stage_in]],
    constant DownsampleUniforms& u [[buffer(0)]],
    texture2d<float> srcTex [[texture(0)]],
    sampler sampLinear [[sampler(0)]]
) {
    float2 uv = (floor(in.pos.xy) * 2.0 + 1.0) * u.inv_src_size;
    return srcTex.sample(sampLinear, uv);
}
