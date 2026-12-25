// Hierarchical-Z depth pyramid downsample (reverse-Z: stores the minimum depth per block).
// Level 0 reads the full-res DH depth image (2x2 min -> half res); higher levels read the
// previous level from the same storage buffer. Push data layout matches Java HZB_PUSH_DATA_BYTES = 48.
struct HzbParams
{
    uint2 depthTex;   // sampled depth image handle (used when srcIsDepth != 0)
    uint2 hzb;        // storage buffer handle (float words)
    uint srcWidth;    // 16
    uint srcHeight;   // 20
    uint srcOffset;   // 24
    uint srcIsDepth;  // 28
    uint dstWidth;    // 32
    uint dstHeight;   // 36
    uint dstOffset;   // 40
    uint pad;         // 44
};
[[vk::push_constant]] HzbParams hzb;

[shader("compute")]
[numthreads(8, 8, 1)]
void hzbMain(uint3 tid : SV_DispatchThreadID)
{
    int dx = int(tid.x);
    int dy = int(tid.y);
    if (dx >= int(hzb.dstWidth) || dy >= int(hzb.dstHeight)) return;
    int sw = int(hzb.srcWidth);
    int sh = int(hzb.srcHeight);
    float m = 1.0;
    if (hzb.srcIsDepth != 0u)
    {
        DescriptorHandle<Texture2D<float>> depth = (DescriptorHandle<Texture2D<float>>)hzb.depthTex;
        for (int oy = 0; oy < 2; oy++)
        {
            int sy = min(dy * 2 + oy, sh - 1);
            for (int ox = 0; ox < 2; ox++)
            {
                int sx = min(dx * 2 + ox, sw - 1);
                m = min(m, (*depth).Load(int3(sx, sy, 0)));
            }
        }
    }
    else
    {
        DescriptorHandle<StructuredBuffer<float>> src = (DescriptorHandle<StructuredBuffer<float>>)hzb.hzb;
        uint srcBase = hzb.srcOffset;
        for (int oy = 0; oy < 2; oy++)
        {
            int sy = min(dy * 2 + oy, sh - 1);
            for (int ox = 0; ox < 2; ox++)
            {
                int sx = min(dx * 2 + ox, sw - 1);
                m = min(m, (*src)[srcBase + uint(sy * sw + sx)]);
            }
        }
    }
    DescriptorHandle<RWStructuredBuffer<float>> dst = (DescriptorHandle<RWStructuredBuffer<float>>)hzb.hzb;
    (*dst)[hzb.dstOffset + uint(dy * int(hzb.dstWidth) + dx)] = m;
}
