#include "dh_gpu_types.slangh"

// Push data block (vkCmdPushDataEXT); handles are descriptor-heap indices (see TerrainRoot).

// Layout must match the 112-byte push constant block written by Java.
struct CullParams
{
    float4 frustum[6];  // normalized JOML frustum planes (joml FRUSTUM convention: n.x+n.w >= 0 inside)
    uint itemBase;      // first global item index for this pass
    uint itemCount;     // number of items in this pass
    uint countIndex;    // visible count slot (per pass)
    uint compact;       // 1 = compact into visible list, 0 = keep 1:1 order
    uint2 items;
    uint2 indirect;
    uint2 visibleCount;
};
[[vk::push_constant]] CullParams cull;

[shader("compute")]
[numthreads(64, 1, 1)]
void cullMain(uint3 dispatchThreadId : SV_DispatchThreadID)
{
    DescriptorHandle<StructuredBuffer<DrawItem>> items = (DescriptorHandle<StructuredBuffer<DrawItem>>)cull.items;
    DescriptorHandle<RWStructuredBuffer<uint>> indirect = (DescriptorHandle<RWStructuredBuffer<uint>>)cull.indirect;
    DescriptorHandle<RWStructuredBuffer<uint>> visibleCount = (DescriptorHandle<RWStructuredBuffer<uint>>)cull.visibleCount;
    uint local = dispatchThreadId.x;
    if (local >= cull.itemCount)
    {
        return;
    }
    uint itemIndex = cull.itemBase + local;
    DrawItem item = (*items)[itemIndex];
    float3 boundsMin = float3(item.minIndexCount.xyz);
    float3 boundsMax = float3(item.maxFlags.xyz);

    bool visible = true;
    [unroll]
    for (int p = 0; p < 6; p++)
    {
        float4 plane = cull.frustum[p];
        float3 n = plane.xyz;
        float3 corner = float3(
            n.x >= 0.0 ? boundsMax.x : boundsMin.x,
            n.y >= 0.0 ? boundsMax.y : boundsMin.y,
            n.z >= 0.0 ? boundsMax.z : boundsMin.z);
        if (dot(n, corner) + plane.w < 0.0)
        {
            visible = false;
            break;
        }
    }

    uint indexCount = visible ? uint(item.minIndexCount.w) : 0u;
    if (cull.compact != 0u)
    {
        if (visible)
        {
            uint slot;
            InterlockedAdd((*visibleCount)[cull.countIndex], 1u, slot);
            uint base = (cull.itemBase + slot) * 5u;
            (*indirect)[base + 0u] = indexCount;
            (*indirect)[base + 1u] = 1u;
            (*indirect)[base + 2u] = 0u;
            (*indirect)[base + 3u] = 0u;
            (*indirect)[base + 4u] = itemIndex;
        }
    }
    else
    {
        uint base = (cull.itemBase + local) * 5u;
        (*indirect)[base + 0u] = indexCount;
        (*indirect)[base + 1u] = indexCount != 0u ? 1u : 0u;
        (*indirect)[base + 2u] = 0u;
        (*indirect)[base + 3u] = 0u;
        (*indirect)[base + 4u] = itemIndex;
    }
}
