#include "dh_gpu_types.slangh"

// Sorts the transparent pass DrawItems far->near (maxFlags.w holds the node distance).
// Runs as one 64-thread workgroup after terrain_select; skipped when count > SORT_MAX.
struct SortParams
{
    uint2 items;
    uint2 visibleCount;
    uint passBase;
    uint countSlot;
};
[[vk::push_constant]] SortParams sp;

static const uint SORT_MAX = 1024u;
// GPU LOD pass item buffers occupy [0, 3 * GPU_MAX_ITEMS_PER_PASS); the spare tail is sort scratch.
static const int ITEM_TEMP_BASE = int(GPU_MAX_ITEMS_PER_PASS) * 3;
groupshared uint gSortIdx[SORT_MAX];
groupshared float gSortKey[SORT_MAX];

[shader("compute")]
[numthreads(64, 1, 1)]
void sortMain(uint3 dispatchThreadId : SV_DispatchThreadID)
{
    int tid = int(dispatchThreadId.x);
    DescriptorHandle<RWStructuredBuffer<DrawItem>> items =
        (DescriptorHandle<RWStructuredBuffer<DrawItem>>)sp.items;
    DescriptorHandle<RWStructuredBuffer<uint>> visibleCount =
        (DescriptorHandle<RWStructuredBuffer<uint>>)sp.visibleCount;
    uint total = (*visibleCount)[sp.countSlot];
    if (total <= 1u || total > SORT_MAX) { return; }
    int count = int(total);
    int passBase = int(sp.passBase);
    for (uint i = uint(tid); i < SORT_MAX; i += 64u)
    {
        if (i < uint(count))
        {
            gSortIdx[i] = i;
            gSortKey[i] = asfloat((*items)[passBase + int(i)].maxFlags.w);
        }
        else
        {
            gSortIdx[i] = 0xFFFFFFFFu;
            gSortKey[i] = -3.4e38f;
        }
    }
    GroupMemoryBarrierWithGroupSync();
    // bitonic sort, descending key: far sections are drawn first for alpha blending
    for (uint k = 2u; k <= SORT_MAX; k <<= 1u)
    {
        for (uint j = k >> 1u; j > 0u; j >>= 1u)
        {
            for (uint i = uint(tid); i < SORT_MAX; i += 64u)
            {
                uint ixj = i ^ j;
                if (ixj > i)
                {
                    bool up = (i & k) == 0u;
                    float a = gSortKey[i];
                    float b = gSortKey[ixj];
                    bool swap = up ? (a < b) : (a > b);
                    if (swap)
                    {
                        gSortKey[i] = b;
                        gSortKey[ixj] = a;
                        uint ia = gSortIdx[i];
                        gSortIdx[i] = gSortIdx[ixj];
                        gSortIdx[ixj] = ia;
                    }
                }
            }
            GroupMemoryBarrierWithGroupSync();
        }
    }
    for (int i = tid; i < count; i += 64)
    {
        (*items)[ITEM_TEMP_BASE + i] = (*items)[passBase + i];
    }
    AllMemoryBarrierWithGroupSync();
    for (int i = tid; i < count; i += 64)
    {
        (*items)[passBase + i] = (*items)[ITEM_TEMP_BASE + int(gSortIdx[i])];
    }
}
