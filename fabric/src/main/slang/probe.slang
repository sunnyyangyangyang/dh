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
    o.position = float4(uv * 2.0 - 1.0, 0.0, 1.0);
    o.color = float4(0.05, 0.75, 1.0, 0.28);
    o.uv = uv;
    return o;
}

[shader("fragment")]
float4 fragMain(ProbeOut input) : SV_Target
{
    // subtle diagonal stripes so we can see it's raw VK output
    float stripe = 0.85 + 0.15 * step(0.5, frac((input.uv.x + input.uv.y) * 6.0));
    return float4(input.color.rgb * stripe, input.color.a);
}
