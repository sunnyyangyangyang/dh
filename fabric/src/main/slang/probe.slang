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
    // opaque magenta with black diagonal stripes so it's unmistakable
    float stripe = step(0.5, frac((input.uv.x + input.uv.y) * 8.0));
    float3 col = input.color.rgb * (0.35 + 0.65 * stripe);
    return float4(col, 1.0);
}
