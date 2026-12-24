struct ProbePC
{
    uint2 tex;   // DescriptorHandle<Texture2D<float4>> in resource heap
    uint2 samp;  // DescriptorHandle<SamplerState> in sampler heap
    uint2 buf;   // DescriptorHandle<StructuredBuffer<float4>> in resource heap
};
[[vk::push_constant]] ProbePC pc;

struct ProbeOut
{
    float4 position : SV_Position;
    float4 color : COLOR0;
    float2 uv : TEXCOORD0;
};

[shader("vertex")]
ProbeOut vertMain(uint id : SV_VertexID)
{
    float2 uv = float2((id << 1) & 2, id & 2);
    ProbeOut o;
    // z = 0.5 works for DH's reverse-Z depth: it's close to the camera, so
    // the composite's far-fade and depth coverage checks both treat it as drawn.
    o.position = float4(uv * 2.0 - 1.0, 0.5, 1.0);
    o.color = float4(1.0, 0.0, 1.0, 1.0);
    o.uv = uv;
    return o;
}

[shader("fragment")]
float4 fragMain(ProbeOut input) : SV_Target
{
    DescriptorHandle<Texture2D<float4>> tex = (DescriptorHandle<Texture2D<float4>>)pc.tex;
    DescriptorHandle<SamplerState> samp = (DescriptorHandle<SamplerState>)pc.samp;
    DescriptorHandle<StructuredBuffer<float4>> buf = (DescriptorHandle<StructuredBuffer<float4>>)pc.buf;
    float4 sampled = (*tex).Sample((*samp), input.uv);
    float4 tint = (*buf)[0];
    // opaque stripes so it is unmistakable, tinted by sampled image * SSBO value
    float stripe = step(0.5, frac((input.uv.x + input.uv.y) * 8.0));
    float3 col = sampled.rgb * tint.rgb * (0.35 + 0.65 * stripe);
    return float4(col, 1.0);
}
