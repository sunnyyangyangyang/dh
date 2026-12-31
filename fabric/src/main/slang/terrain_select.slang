#include "dh_gpu_types.slangh"

static const int MESH_SLOT_COUNTER_WORDS = 16;
static const int MESH_SLOT_MIN_Y_WORD = 6;
static const int MESH_SLOT_MAX_Y_WORD = 9;

// Push data block (vkCmdPushDataEXT); handles are descriptor-heap indices (see TerrainRoot).

// Push constant block written by Java (matches RawVkGpuTerrainRenderer.SELECT_PUSH_DATA_BYTES).
struct SelectParams
{
    int4 player;    // x = selection player block X, y = selection player block Z, z = worldMinY, w = worldMaxY
    int4 params0;   // x = nodeCount, y = passBase, z = countIndex, w = passIndex (0 opaque, 1 withoutSSAO, 2 transparent)
    int4 params1;   // x = maxLeafDetail, y = minRootDetail, z = sectionMinDetail, w = rootCount
    float4 drop;    // x = detailDropOffDistanceUnit, y = detailDropOffLogBase, z = zoom max view distance, w unused
    float4 zoom;    // x = magnification, y = coneTanHalfAngle, z = lookDirX, w = lookDirZ
    int4 rootsA;    // root node indices 0-3
    int4 rootsB;    // root node indices 4-7
    int4 rootsC;    // root node indices 8-11
    int4 rootsD;    // root node indices 12-15
    uint2 items;
    uint2 visibleCount;
    uint2 scene;
    uint2 wrappers;
    uint2 meshCounts;
};
[[vk::push_constant]] SelectParams select;

// Node selection is completely local: a node is selected when it is visited (all ancestors
// descend) and its own rule picks it. Parent indices live in SceneNode.minCorner.z, so one
// thread per scene node can evaluate selection and emit its wrappers without a tree walk.
// Mirrors LodQuadTree.calcExpectedDetailLevel: when zoomed in, nodes inside the camera's
// directional detail cone get their distance divided by the magnification.
bool coneIntersectsCircle(float dx, float dz, float radius)
{
    float along = dx * select.zoom.z + dz * select.zoom.w;
    if (along < -radius) { return false; }
    if (along - radius > select.drop.z) { return false; }
    float across = abs(dx * select.zoom.w - dz * select.zoom.z);
    return across <= along * select.zoom.y + radius;
}

int expectedDetailFor(SceneNode node)
{
    float dx = float(node.centerDetail.x - select.player.x);
    float dz = float(node.centerDetail.y - select.player.y);
    float dist = max(sqrt(dx * dx + dz * dz), 0.0001);
    // HIGHEST_DOWNSAMPLE_DETAIL_LEVEL = 12 (section detail levels 12+ can't zoom)
    if (select.zoom.x > 1.0 && node.centerDetail.w < 12
        && coneIntersectsCircle(dx, dz, float(node.centerDetail.z) * 0.70710678))
    {
        dist = max(dist / select.zoom.x, 0.0001);
    }
    int rawDetail = int(log(dist / select.drop.x) / select.drop.y);
    return min(max(rawDetail, select.params1.x), select.params1.y) + select.params1.z;
}

bool nodeSelects(SceneNode node, int expectedDetail)
{
    bool hasContainer = (node.minCorner.w & 1) != 0;
    bool childrenCover = (node.minCorner.w & 2) != 0;
    if (node.centerDetail.w <= expectedDetail) { return hasContainer; }
    return !childrenCover && hasContainer;
}

bool nodeDescends(SceneNode node, int expectedDetail)
{
    bool hasContainer = (node.minCorner.w & 1) != 0;
    bool childrenCover = (node.minCorner.w & 2) != 0;
    if (node.centerDetail.w <= expectedDetail) { return !hasContainer; }
    return childrenCover || !hasContainer;
}

void selectEmit(DescriptorHandle<RWStructuredBuffer<DrawItem>> items,
    DescriptorHandle<RWStructuredBuffer<uint>> visibleCount,
    uint countSlot, int passBase, DrawItem item)
{
    uint slot;
    InterlockedAdd((*visibleCount)[countSlot], 1u, slot);
    if (slot < uint(GPU_MAX_ITEMS_PER_PASS))
    {
        (*items)[passBase + int(slot)] = item;
    }
}

// Hierarchical LOD selection on the uploaded render-section tree.
// Same rules as LodQuadTree's recursion (including the zoom detail cone):
//   - detail <= expected: render this node if it has uploaded buffers; otherwise descend.
//   - detail > expected: descend when all 4 children exist and are coverable; otherwise render
//     this node if it has buffers (fallback while finer sections are still loading), else descend.
// Node flags live in minCorner.w: bit0 = has container, bit1 = childrenCover.
[shader("compute")]
[numthreads(64, 1, 1)]
void selectMain(uint3 dispatchThreadId : SV_DispatchThreadID)
{
    int nodeIndex = int(dispatchThreadId.x);
    int nodeCount = select.params0.x;
    if (nodeIndex >= nodeCount) { return; }
    DescriptorHandle<StructuredBuffer<SceneNode>> scene =
        (DescriptorHandle<StructuredBuffer<SceneNode>>)select.scene;
    SceneNode node = (*scene)[nodeIndex];
    // A node without a container can never be selected; skip the distance math and ancestor walk.
    if ((node.minCorner.w & 1) == 0) { return; }
    int expectedDetail = expectedDetailFor(node);
    if (!nodeSelects(node, expectedDetail)) { return; }
    int parent = node.minCorner.z;
    int guard = 0;
    while (parent >= 0 && guard < 64)
    {
        SceneNode ancestor = (*scene)[parent];
        if (!nodeDescends(ancestor, expectedDetailFor(ancestor))) { return; }
        parent = ancestor.minCorner.z;
        guard++;
    }
    if (parent >= 0) { return; }

    DescriptorHandle<RWStructuredBuffer<DrawItem>> items =
        (DescriptorHandle<RWStructuredBuffer<DrawItem>>)select.items;
    DescriptorHandle<RWStructuredBuffer<uint>> visibleCount =
        (DescriptorHandle<RWStructuredBuffer<uint>>)select.visibleCount;
    DescriptorHandle<StructuredBuffer<WrapperInfo>> wrappers =
        (DescriptorHandle<StructuredBuffer<WrapperInfo>>)select.wrappers;
    DescriptorHandle<StructuredBuffer<uint>> meshCounts =
        (DescriptorHandle<StructuredBuffer<uint>>)select.meshCounts;
    int passIndex = select.params0.w;
    int passBase = select.params0.y;
    uint countSlot = 3u + uint(select.params0.z);
    float ddx = float(node.centerDetail.x - select.player.x);
    float ddz = float(node.centerDetail.y - select.player.y);
    float dist = max(sqrt(ddx * ddx + ddz * ddz), 0.0001);

    int firstWrapper;
    int wrapperCount;
    if (passIndex == 0)
    {
        firstWrapper = node.passOpaque.x;
        wrapperCount = node.passOpaque.y;
    }
    else if (passIndex == 1)
    {
        firstWrapper = node.passNoSsao.x;
        wrapperCount = node.passNoSsao.y;
    }
    else
    {
        firstWrapper = node.passTransparent.x;
        wrapperCount = node.passTransparent.y;
    }

    for (int w = 0; w < wrapperCount; w++)
    {
        int wrapperIndex = firstWrapper + w;
        WrapperInfo wrapperInfo = (*wrappers)[wrapperIndex];
        uint wrapperSelector = uint(wrapperInfo.indexCountPad.x);
        int aabbMinY = select.player.z;
        int aabbMaxY = select.player.w;
        if ((wrapperSelector & 0x80000000u) != 0u)
        {
            int boundSlot = int(wrapperSelector & 0x7FFFFFFFu);
            uint slotBase = uint(boundSlot) * uint(MESH_SLOT_COUNTER_WORDS);
            int bMin = int((*meshCounts)[slotBase + uint(MESH_SLOT_MIN_Y_WORD + passIndex)]);
            int bMax = int((*meshCounts)[slotBase + uint(MESH_SLOT_MAX_Y_WORD + passIndex)]);
            if (bMin != 0x7FFFFFFF && bMin <= bMax)
            {
                aabbMinY = select.player.z + bMin;
                aabbMaxY = select.player.z + bMax;
            }
        }
        else
        {
            int bMin = wrapperInfo.indexCountPad.z;
            int bMax = wrapperInfo.indexCountPad.w;
            if (bMin != 0x7FFFFFFF && bMin <= bMax)
            {
                aabbMinY = select.player.z + bMin;
                aabbMaxY = select.player.z + bMax;
            }
        }
        if ((wrapperSelector & 0x80000000u) != 0u)
        {
            int slot = int(wrapperSelector & 0x7FFFFFFFu);
            uint count = (*meshCounts)[uint(slot) * uint(MESH_SLOT_COUNTER_WORDS) + uint(passIndex)];
            if (count == 0u) { continue; }
            uint maxRecords = (passIndex == 0) ? uint(MESH_OPAQUE_MAX_RECORDS)
                    : ((passIndex == 1) ? uint(MESH_NOSSAO_MAX_RECORDS) : uint(MESH_TRANSPARENT_MAX_RECORDS));
            uint pageOffset = (passIndex == 0) ? 0u
                    : ((passIndex == 1) ? uint(MESH_OPAQUE_PAGES) : uint(MESH_OPAQUE_PAGES + MESH_NOSSAO_PAGES));
            uint used = min(count, maxRecords);
            uint pages = (used + uint(MESH_PAGE_RECORDS - 1)) >> uint(MESH_PAGE_SHIFT);
            uint pageTableWord = uint(MESH_PAGE_TABLE_BASE_WORD) + uint(slot) * uint(MESH_SLOT_PAGES) + pageOffset;
            int remaining = int(used);
            uint pg = 0u;
            while (remaining > 0 && pg < pages)
            {
                uint pageId = (*meshCounts)[pageTableWord + pg];
                if (pageId == 0xFFFFFFFFu) { break; }
                // Merge physically consecutive pages into one draw segment (up to 32768 quads).
                uint maxRunPages = min(pages - pg, uint(remaining + MESH_PAGE_RECORDS - 1) >> uint(MESH_PAGE_SHIFT));
                uint runPages = 1u;
                while (runPages < maxRunPages
                        && (*meshCounts)[pageTableWord + pg + runPages] == pageId + runPages)
                {
                    runPages++;
                }
                int runQuads = min(remaining, int(runPages) * MESH_PAGE_RECORDS);
                int runOffset = 0;
                while (runOffset < runQuads)
                {
                    int chunkQuads = min(runQuads - runOffset, 32768);
                    uint selector = SELECTOR_MAIN | (uint((pageId << uint(MESH_PAGE_SHIFT)) + uint(runOffset)));
                    DrawItem item;
                    item.modelOffsetSlot = int4(node.minCorner.x, select.player.z, node.minCorner.y,
                            int(selector));
                    item.minIndexCount = int4(node.minCorner.x, aabbMinY, node.minCorner.y, chunkQuads * 6);
                    item.maxFlags = int4(node.minCorner.x + node.centerDetail.z, aabbMaxY, node.minCorner.y + node.centerDetail.z,
                            (passIndex == 2) ? asint(dist) : 0);
                    selectEmit(items, visibleCount, countSlot, passBase, item);
                    runOffset += chunkQuads;
                }
                remaining -= runQuads;
                pg += runPages;
            }
        }
        else
        {
            int indexCount = int(wrapperSelector);
            DrawItem item;
            item.modelOffsetSlot = int4(node.minCorner.x, select.player.z, node.minCorner.y, wrapperInfo.indexCountPad.y);
            item.minIndexCount = int4(node.minCorner.x, aabbMinY, node.minCorner.y, indexCount);
            item.maxFlags = int4(node.minCorner.x + node.centerDetail.z, aabbMaxY, node.minCorner.y + node.centerDetail.z,
                    (passIndex == 2) ? asint(dist) : 0);
            selectEmit(items, visibleCount, countSlot, passBase, item);
        }
    }
}
