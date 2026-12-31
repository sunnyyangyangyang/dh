#include "dh_cull.slangh"

// Same as terrain_cull.slang, but the item count is produced on the GPU by terrain_select.slang
// (stored at (*visibleCount)[3 + countIndex]). The CPU dispatches a fixed number of groups covering
// GPU_MAX_ITEMS_PER_PASS, so the non-compacted (transparent) path also zeroes the trailing commands.
[shader("compute")]
[numthreads(64, 1, 1)]
void cullMain(uint3 dispatchThreadId : SV_DispatchThreadID)
{
    DescriptorHandle<StructuredBuffer<DrawItem>> items = (DescriptorHandle<StructuredBuffer<DrawItem>>)cull.items;
    DescriptorHandle<RWStructuredBuffer<uint>> indirect = (DescriptorHandle<RWStructuredBuffer<uint>>)cull.indirect;
    DescriptorHandle<RWStructuredBuffer<uint>> visibleCount = (DescriptorHandle<RWStructuredBuffer<uint>>)cull.visibleCount;
    uint local = dispatchThreadId.x;
    uint itemCount = (*visibleCount)[3u + cull.countIndex];
    if (local >= itemCount)
    {
        if (cull.compact == 0u)
        {
            uint zeroBase = (cull.itemBase + local) * 5u;
            (*indirect)[zeroBase + 0u] = 0u;
            (*indirect)[zeroBase + 1u] = 0u;
            (*indirect)[zeroBase + 2u] = 0u;
            (*indirect)[zeroBase + 3u] = 0u;
            (*indirect)[zeroBase + 4u] = cull.itemBase + local;
        }
        // compact == 2: GPU transparent pass; the draw count comes from the select
        // pass (visibleCount[3 + countIndex]), so trailing commands are never read.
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
    bool frustumVisible = visible;
    int hzbDiag = 0;
    if (frustumVisible && hzbOccluded(boundsMin, boundsMax, hzbDiag))
    {
        visible = false;
    }
    if (cull.statsEnabled != 0u)
    {
        uint statsBase = 6u + cull.countIndex * 3u;
        InterlockedAdd((*visibleCount)[statsBase + 0u], 1u);
        if (!visible)
        {
            InterlockedAdd((*visibleCount)[statsBase + (frustumVisible ? 2u : 1u)], 1u);
        }
        if (frustumVisible)
        {
            InterlockedAdd((*visibleCount)[16u + uint(hzbDiag)], 1u);
        }
        if (visible)
        {
            InterlockedAdd((*visibleCount)[24u + cull.countIndex], uint(item.minIndexCount.w) / 6u);
        }
    }

    uint indexCount = visible ? uint(item.minIndexCount.w) : 0u;
    if (cull.compact == 1u)
    {
        if (visible)
        {
            uint slot;
            InterlockedAdd((*visibleCount)[cull.countIndex], 1u, slot);
            uint base = (cull.itemBase + slot) * 5u;
            if (cull.meshOutput != 0u)
            {
                uint quads = indexCount / 6u;
                (*indirect)[base + 0u] = (quads + 31u) / 32u;
                (*indirect)[base + 1u] = 1u;
                (*indirect)[base + 2u] = 1u;
                (*indirect)[base + 3u] = itemIndex;
                (*indirect)[base + 4u] = 0u;
            }
            else
            {
                (*indirect)[base + 0u] = indexCount;
                (*indirect)[base + 1u] = 1u;
                (*indirect)[base + 2u] = 0u;
                (*indirect)[base + 3u] = 0u;
                (*indirect)[base + 4u] = itemIndex;
            }
        }
    }
    else
    {
        uint base = (cull.itemBase + local) * 5u;
        if (cull.meshOutput != 0u)
        {
            uint quads = indexCount / 6u;
            (*indirect)[base + 0u] = (quads + 31u) / 32u;
            (*indirect)[base + 1u] = 1u;
            (*indirect)[base + 2u] = 1u;
            (*indirect)[base + 3u] = itemIndex;
            (*indirect)[base + 4u] = 0u;
        }
        else
        {
            (*indirect)[base + 0u] = indexCount;
            (*indirect)[base + 1u] = indexCount != 0u ? 1u : 0u;
            (*indirect)[base + 2u] = 0u;
            (*indirect)[base + 3u] = 0u;
            (*indirect)[base + 4u] = itemIndex;
        }
    }
}
