cbuffer OverlayUniforms : register(b0) {
    float4 u_v0;
    float4 u_v1;
    float4 u_v2;
    float4 u_v3;
    float4 u_v4;
};

struct SolidVSIn {
    float2 pos : POSITION;
};

struct SolidVSOut {
    float4 pos : SV_Position;
};

SolidVSOut p2l_ov_solid_vs(SolidVSIn input) {
    float4 tr = u_v0;
    float2 ts = u_v1.xy;
    float2 px = float2(tr.x * input.pos.x + tr.y, tr.z * input.pos.y + tr.w);
    SolidVSOut o;
    o.pos = float4(px.x / ts.x * 2.0 - 1.0, 1.0 - px.y / ts.y * 2.0, 0.0, 1.0);
    return o;
}

float4 p2l_ov_solid_fs(SolidVSOut input) : SV_Target0 {
    return u_v2;
}

struct LineVSIn {
    float4 seg : TEXCOORD0;
    uint vid   : SV_VertexID;
};

struct LineVSOut {
    float4 pos    : SV_Position;
    float  across : TEXCOORD0;
};

LineVSOut p2l_ov_line_vs(LineVSIn input) {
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

float4 p2l_ov_line_fs(LineVSOut input) : SV_Target0 {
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

PointVSOut p2l_ov_point_vs(PointVSIn input) {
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

float4 p2l_ov_point_fs(PointVSOut input) : SV_Target0 {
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
