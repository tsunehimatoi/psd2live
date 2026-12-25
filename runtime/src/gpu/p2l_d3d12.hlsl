cbuffer Uniforms : register(b0) {
    float4 u_v0;
    float4 u_v1;
    float4 u_v2;
    float4 u_v3;
    float4 u_v4;
    int4   u_i5;
    float4 u_v6;
    float4 u_v7;
    float4 u_v8;
};

Texture2D<float4> tex0 : register(t0);
Texture2D<float4> tex1 : register(t1);
Texture2D<float4> tex2 : register(t2);
SamplerState samp0 : register(s0);
SamplerState sampLinear : register(s1);

struct MeshVSIn {
    float2 pos : POSITION;
    float2 uv  : TEXCOORD0;
};

struct MeshVSOut {
    float4 pos     : SV_Position;
    float2 uv      : TEXCOORD0;
    float2 raw_pos : TEXCOORD1;
};

MeshVSOut p2l_mesh_vs(MeshVSIn input) {
    float4 tr = u_v0;
    float2 ts = u_v1.xy;
    float2 px = float2(tr.x * input.pos.x + tr.y, tr.z * input.pos.y + tr.w);
    MeshVSOut o;
    o.pos = float4(px.x / ts.x * 2.0 - 1.0, 1.0 - px.y / ts.y * 2.0, 0.0, 1.0);
    o.uv = input.uv;
    o.raw_pos = input.pos;
    return o;
}

float4 p2l_mesh_fs(MeshVSOut input) : SV_Target0 {
    int shader_kind = u_i5.x;
    int flip_y = u_i5.y;
    if (shader_kind == 1) {
        return u_v2;
    }
    if (shader_kind == 2) {
        float a = tex0.Sample(samp0, input.uv).a;
        if (a <= 0.0) discard;
        return float4(0.0, 0.0, 0.0, a);
    }
    if (shader_kind == 3) {
        float art_a = tex0.Sample(samp0, input.uv).a;
        if (art_a <= 0.001) discard;
        float3 rp = float3(input.raw_pos, 1.0);
        float3 p = float3(dot(u_v6.xyz, rp), dot(u_v7.xyz, rp), dot(u_v8.xyz, rp));
        float2 suv = p.xy / max(abs(p.z), 1e-6) * sign(p.z);
        if (flip_y != 0) suv.y = 1.0 - suv.y;
        float4 ext = tex2.Sample(sampLinear, clamp(suv, 0.0, 1.0));
        if (ext.a <= 0.0) discard;
        float3 rgb = ext.rgb * u_v3.xyz;
        rgb += u_v4.xyz * (ext.a - rgb);
        float scale = art_a * u_v3.w;
        int mm = int(u_v4.w + 0.5);
        if (mm >= 1) {
            float m = tex1.Load(int3(int2(input.pos.xy), 0)).a;
            scale *= (mm == 2) ? (1.0 - m) : m;
        }
        if (scale <= 0.0) discard;
        return float4(rgb * scale, ext.a * scale);
    }
    float4 c = tex0.Sample(samp0, input.uv);
    if (c.a <= 0.0) discard;
    float3 rgb = c.rgb * u_v3.xyz;
    rgb += u_v4.xyz * (c.a - rgb);
    float scale = u_v3.w;
    int mm = int(u_v4.w + 0.5);
    if (mm >= 1) {
        float m = tex1.Load(int3(int2(input.pos.xy), 0)).a;
        scale *= (mm == 2) ? (1.0 - m) : m;
    }
    if (scale <= 0.0) discard;
    return float4(rgb * scale, c.a * scale);
}

struct FullOut {
    float4 pos : SV_Position;
};

FullOut p2l_fullscreen_vs(uint vid : SV_VertexID) {
    float2 corner = float2(float((vid << 1) & 2), float(vid & 2));
    FullOut o;
    o.pos = float4(corner.x * 2.0 - 1.0, 1.0 - corner.y * 2.0, 0.0, 1.0);
    return o;
}

float lum3(float3 c) { return 0.3 * c.r + 0.59 * c.g + 0.11 * c.b; }
float3 clipColor3(float3 c) {
    float l = lum3(c);
    float n = min(c.r, min(c.g, c.b));
    float x = max(c.r, max(c.g, c.b));
    if (n < 0.0) c = l + (c - l) * l / (l - n);
    if (x > 1.0) c = l + (c - l) * (1.0 - l) / (x - l);
    return c;
}
float3 setLum3(float3 c, float l) { return clipColor3(c + (l - lum3(c))); }
float sat3(float3 c) { return max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b)); }
float3 setSat3(float3 c, float s) {
    float mn = min(c.r, min(c.g, c.b));
    float mx = max(c.r, max(c.g, c.b));
    return (mx > mn) ? (c - mn) * s / (mx - mn) : float3(0.0, 0.0, 0.0);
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
float3 blendColor3(int colorMode, float3 Cb, float3 Cs) {
    if (colorMode == 16) return setLum3(setSat3(Cs, sat3(Cb)), lum3(Cb));
    if (colorMode == 17) return setLum3(Cs, lum3(Cb));
    return float3(blendChannel(colorMode, Cb.r, Cs.r), blendChannel(colorMode, Cb.g, Cs.g), blendChannel(colorMode, Cb.b, Cs.b));
}

float4 p2l_composite_fs(FullOut input) : SV_Target0 {
    int4 modes = asint(u_v0);
    int color_mode = modes.x;
    int alpha_mode = modes.y;
    int use_mask = modes.z;
    int invert_mask = modes.w;
    float3 mult_col = u_v1.xyz;
    float opacity = u_v1.w;
    float3 scr_col = u_v2.xyz;

    int3 px = int3(int2(input.pos.xy), 0);
    float4 layer = tex0.Load(px);
    float layerScale = opacity;
    if (use_mask != 0) {
        float cov = tex2.Load(px).a;
        layerScale *= (invert_mask != 0) ? (1.0 - cov) : cov;
    }
    layer *= layerScale;
    if (layer.a <= 0.0) discard;
    float4 dest = tex1.Load(px);
    float srcA = layer.a;
    float dstA = dest.a;
    float3 Cs = (srcA > 0.0) ? clamp(layer.rgb / srcA, 0.0, 1.0) : float3(0.0, 0.0, 0.0);
    Cs = Cs * mult_col;
    Cs = Cs + scr_col - Cs * scr_col;
    float3 Cb = (dstA > 0.0) ? clamp(dest.rgb / dstA, 0.0, 1.0) : float3(0.0, 0.0, 0.0);
    float4 outColor;
    if (color_mode == 1 || color_mode == 2 || (alpha_mode == 0 && color_mode == 0)) {
        float3 srcPremul = Cs * srcA;
        if (color_mode == 0) {
            outColor = float4(srcPremul + dest.rgb * (1.0 - srcA), srcA + dstA * (1.0 - srcA));
        } else if (color_mode == 1) {
            outColor = float4(srcPremul + dest.rgb, dstA);
        } else {
            outColor = float4(srcPremul * dest.rgb + dest.rgb * (1.0 - srcA), dstA);
        }
    } else {
        float p0 = srcA * dstA;
        if (alpha_mode == 3) p0 = min(srcA, dstA);
        else if (alpha_mode == 4) p0 = max(srcA + dstA - 1.0, 0.0);
        float w = (srcA > 0.0) ? p0 / srcA : 0.0;
        float3 mixed = (1.0 - w) * Cs + w * blendColor3(color_mode, Cb, Cs);
        float Fa = 1.0;
        float Fb = 1.0 - srcA;
        if (alpha_mode == 1) { Fa = dstA; Fb = 1.0 - srcA; }
        else if (alpha_mode == 2) { Fa = 0.0; Fb = 1.0 - srcA; }
        else if (alpha_mode == 3) { Fa = 1.0; Fb = (dstA <= 0.0 || srcA >= dstA) ? 0.0 : 1.0 - srcA / dstA; }
        else if (alpha_mode == 4) { Fa = 1.0; Fb = (dstA <= 0.0) ? 0.0 : min(1.0, (1.0 - srcA) / dstA); }
        outColor = float4(srcA * Fa * mixed + dstA * Fb * Cb, srcA * Fa + dstA * Fb);
    }
    return clamp(outColor, 0.0, 1.0);
}

struct LineVSIn {
    float4 seg : TEXCOORD0;
    uint vid   : SV_VertexID;
};

struct LineVSOut {
    float4 pos    : SV_Position;
    float  across : TEXCOORD0;
};

LineVSOut p2l_line_vs(LineVSIn input) {
    float4 tr = u_v0;
    float2 ts = u_v1.xy;
    float width_px = u_v1.z;
    float2 corner = float2(float(input.vid & 1u), (input.vid >= 2u) ? 1.0 : -1.0);
    float2 pa = float2(tr.x * input.seg.x + tr.y, tr.z * input.seg.y + tr.w);
    float2 pb = float2(tr.x * input.seg.z + tr.y, tr.z * input.seg.w + tr.w);
    float2 along = pb - pa;
    float span = max(length(along), 1e-4);
    float2 dir = along / span;
    float2 normal = float2(-dir.y, dir.x);
    float reach = width_px * 0.5 + 1.0;
    float2 p = lerp(pa, pb, corner.x) + normal * (corner.y * reach) + dir * ((corner.x * 2.0 - 1.0) * 0.5);
    LineVSOut o;
    o.across = corner.y * reach;
    o.pos = float4(p.x / ts.x * 2.0 - 1.0, 1.0 - p.y / ts.y * 2.0, 0.0, 1.0);
    return o;
}

float4 p2l_line_fs(LineVSOut input) : SV_Target0 {
    float width_px = u_v1.z;
    float once_flag = u_v1.w;
    float cov = clamp(width_px * 0.5 + 0.5 - abs(input.across), 0.0, 1.0);
    if (cov <= 0.0 || (once_flag > 0.0 && cov < 0.5)) discard;
    return u_v2 * cov;
}

struct PointVSIn {
    float2 center : TEXCOORD0;
    uint vid      : SV_VertexID;
};

struct PointVSOut {
    float4 pos    : SV_Position;
    float2 offset : TEXCOORD0;
};

PointVSOut p2l_point_vs(PointVSIn input) {
    float4 tr = u_v0;
    float2 ts = u_v1.xy;
    float radius_px = u_v1.z;
    float2 corner = float2(float(input.vid & 1u), float((input.vid >> 1u) & 1u));
    float2 pc = float2(tr.x * input.center.x + tr.y, tr.z * input.center.y + tr.w);
    float extent = radius_px + 1.0;
    float2 off = (corner * 2.0 - 1.0) * extent;
    float2 p = pc + off;
    PointVSOut o;
    o.offset = off;
    o.pos = float4(p.x / ts.x * 2.0 - 1.0, 1.0 - p.y / ts.y * 2.0, 0.0, 1.0);
    return o;
}

float4 p2l_point_fs(PointVSOut input) : SV_Target0 {
    float radius_px = u_v1.z;
    float ring_px = u_v1.w;
    float once_flag = u_v4.x;
    float d = length(input.offset);
    float outside = clamp(d - radius_px + 0.5, 0.0, 1.0);
    float inside = (ring_px > 0.0) ? clamp(d - (radius_px - ring_px) + 0.5, 0.0, 1.0) : 0.0;
    float4 col = lerp(u_v2, u_v3, inside);
    float cov = 1.0 - outside;
    if (cov <= 0.0 || (once_flag > 0.0 && cov < 0.5)) discard;
    return col * cov;
}

float4 p2l_downsample_fs(FullOut input) : SV_Target0 {
    float2 uv = (floor(input.pos.xy) * 2.0 + 1.0) * u_v0.xy;
    return tex0.Sample(sampLinear, uv);
}
