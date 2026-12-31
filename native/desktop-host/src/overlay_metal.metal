#include <metal_stdlib>
using namespace metal;

struct SolidUniforms {
    float4 transform;
    float2 target_size;
    float2 _pad0;
    float4 solid_rgba;
};

struct SolidVaryings {
    float4 pos [[position]];
};

vertex SolidVaryings p2l_ov_solid_vs(
    uint vid [[vertex_id]],
    const device float2* positions [[buffer(0)]],
    constant SolidUniforms& u [[buffer(1)]]
) {
    float2 raw = positions[vid];
    float2 px = float2(u.transform.x * raw.x + u.transform.y, u.transform.z * raw.y + u.transform.w);
    SolidVaryings out;
    out.pos = float4(px.x / u.target_size.x * 2.0 - 1.0, 1.0 - px.y / u.target_size.y * 2.0, 0.0, 1.0);
    return out;
}

fragment float4 p2l_ov_solid_fs(
    SolidVaryings in [[stage_in]],
    constant SolidUniforms& u [[buffer(1)]]
) {
    return u.solid_rgba;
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

vertex LineVaryings p2l_ov_line_vs(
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

fragment float4 p2l_ov_line_fs(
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

vertex PointVaryings p2l_ov_point_vs(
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

fragment float4 p2l_ov_point_fs(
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
