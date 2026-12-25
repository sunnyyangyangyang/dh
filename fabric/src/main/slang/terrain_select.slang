#include "dh_gpu_types.slangh"

static const int MESH_SLOT_COUNTER_WORDS = 16;
static const int MESH_SLOT_MIN_Y_WORD = 6;
static const int MESH_SLOT_MAX_Y_WORD = 9;

// Push data block (vkCmdPushDataEXT); handles are descriptor-heap indices (see TerrainRoot).

// 128-byte push constant block written by Java (matches RawVkGpuTerrainRenderer.SELECT_PUSH_CONSTANT_BYTES).
struct SelectParams
{
    int4 player;    // x = selection player block X, y = selection player block Z, z = worldMinY, w = worldMaxY
    int4 params0;   // x = nodeCount, y = passBase, z = countIndex, w = passIndex (0 opaque, 1 withoutSSAO, 2 transparent)
    int4 params1;   // x = maxLeafDetail, y = minRootDetail, z = sectionMinDetail, w = rootCount
    float4 drop;    // x = detailDropOffDistanceUnit, y = detailDropOffLogBase, zw unused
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

SceneNode getSceneNode(int nodeIndex)
{
    DescriptorHandle<StructuredBuffer<SceneNode>> scene = (DescriptorHandle<StructuredBuffer<SceneNode>>)select.scene;
    return (*scene)[nodeIndex];
}

float sceneNodeDistance(int nodeIndex)
{
    SceneNode node = getSceneNode(nodeIndex);
    float dx = float(node.centerDetail.x - select.player.x);
    float dz = float(node.centerDetail.y - select.player.y);
    return sqrt(dx * dx + dz * dz);
}

// Opaque passes compact visible items in the cull pass, so root subtrees can append in any
// order through an atomic counter. Transparent must stay far-to-near, so it keeps the single
// threaded traversal that emits roots near->far with a LIFO stack (far popped first).
void selectEmit(DescriptorHandle<RWStructuredBuffer<DrawItem>> items,
    DescriptorHandle<RWStructuredBuffer<uint>> visibleCount,
    uint countSlot, int passBase, DrawItem item, inout int emitted, bool parallel)
{
    if (parallel)
    {
        uint slot;
        InterlockedAdd((*visibleCount)[countSlot], 1u, slot);
        if (slot < uint(GPU_MAX_ITEMS_PER_PASS))
        {
            (*items)[passBase + int(slot)] = item;
        }
    }
    else
    {
        if (emitted >= GPU_MAX_ITEMS_PER_PASS) return;
        (*items)[passBase + emitted] = item;
        emitted++;
    }
}

// Hierarchical LOD selection on the uploaded render-section tree.
// Same rules as LodQuadTree's recursion (non-zoomed):
//   - detail <= expected: render this node if it has uploaded buffers; otherwise descend.
//   - detail > expected: descend when all 4 children exist and are coverable; otherwise render
//     this node if it has buffers (fallback while finer sections are still loading), else descend.
// Selected nodes emit this pass's DrawItems. Node flags live in minCorner.w: bit0 = has container,
// bit1 = childrenCover.
[shader("compute")]
[numthreads(64, 1, 1)]
void selectMain(uint3 dispatchThreadId : SV_DispatchThreadID)
{
    DescriptorHandle<RWStructuredBuffer<DrawItem>> items = (DescriptorHandle<RWStructuredBuffer<DrawItem>>)select.items;
    DescriptorHandle<RWStructuredBuffer<uint>> visibleCount = (DescriptorHandle<RWStructuredBuffer<uint>>)select.visibleCount;
    DescriptorHandle<StructuredBuffer<WrapperInfo>> wrappers = (DescriptorHandle<StructuredBuffer<WrapperInfo>>)select.wrappers;
    DescriptorHandle<StructuredBuffer<uint>> meshCounts = (DescriptorHandle<StructuredBuffer<uint>>)select.meshCounts;
    int passIndex = select.params0.w;
    bool parallel = passIndex != 2;
    int tid = int(dispatchThreadId.x);
    int rootCount = select.params1.w;
    int localRoots[16];
    int localRootCount = 0;
    if (parallel)
    {
        if (tid >= rootCount) return;
        int rootIndex;
        if (tid < 4) rootIndex = (tid == 0) ? select.rootsA.x : (tid == 1) ? select.rootsA.y : (tid == 2) ? select.rootsA.z : select.rootsA.w;
        else if (tid < 8) rootIndex = (tid == 4) ? select.rootsB.x : (tid == 5) ? select.rootsB.y : (tid == 6) ? select.rootsB.z : select.rootsB.w;
        else if (tid < 12) rootIndex = (tid == 8) ? select.rootsC.x : (tid == 9) ? select.rootsC.y : (tid == 10) ? select.rootsC.z : select.rootsC.w;
        else rootIndex = (tid == 12) ? select.rootsD.x : (tid == 13) ? select.rootsD.y : (tid == 14) ? select.rootsD.z : select.rootsD.w;
        localRoots[0] = rootIndex;
        localRootCount = 1;
    }
    else
    {
        if (tid != 0) return;
        localRoots[0] = select.rootsA.x; localRoots[1] = select.rootsA.y; localRoots[2] = select.rootsA.z; localRoots[3] = select.rootsA.w;
        localRoots[4] = select.rootsB.x; localRoots[5] = select.rootsB.y; localRoots[6] = select.rootsB.z; localRoots[7] = select.rootsB.w;
        localRoots[8] = select.rootsC.x; localRoots[9] = select.rootsC.y; localRoots[10] = select.rootsC.z; localRoots[11] = select.rootsC.w;
        localRoots[12] = select.rootsD.x; localRoots[13] = select.rootsD.y; localRoots[14] = select.rootsD.z; localRoots[15] = select.rootsD.w;
        localRootCount = rootCount;
        // sort roots near -> far so the far ones are popped first from the LIFO stack
        float rootDist[16];
        for (int i = 0; i < localRootCount; i++)
        {
            rootDist[i] = sceneNodeDistance(localRoots[i]);
        }
        for (int i = 1; i < localRootCount; i++)
        {
            int key = localRoots[i];
            float keyDist = rootDist[i];
            int j = i - 1;
            while (j >= 0 && rootDist[j] > keyDist)
            {
                localRoots[j + 1] = localRoots[j];
                rootDist[j + 1] = rootDist[j];
                j--;
            }
            localRoots[j + 1] = key;
            rootDist[j + 1] = keyDist;
        }
    }

    int stack[256];
    int sp = 0;
    for (int i = 0; i < localRootCount; i++)
    {
        stack[sp++] = localRoots[i];
    }

    int passBase = select.params0.y;
    uint countSlot = 3u + uint(select.params0.z);
    int emitted = 0;
    while (sp > 0)
    {
        int nodeIndex = stack[--sp];
        SceneNode node = getSceneNode(nodeIndex);
        float dx = float(node.centerDetail.x - select.player.x);
        float dz = float(node.centerDetail.y - select.player.y);
        float dist = max(sqrt(dx * dx + dz * dz), 0.0001);
        int rawDetail = int(log(dist / select.drop.x) / select.drop.y);
        int expectedDetail = min(max(rawDetail, select.params1.x), select.params1.y) + select.params1.z;
        int flags = node.minCorner.w;
        bool hasContainer = (flags & 1) != 0;
        bool childrenCover = (flags & 2) != 0;

        bool selectThis = false;
        bool descend = false;
        if (node.centerDetail.w <= expectedDetail)
        {
            if (hasContainer) { selectThis = true; } else { descend = true; }
        }
        else
        {
            if (childrenCover) { descend = true; }
            else if (hasContainer) { selectThis = true; }
            else { descend = true; }
        }

        if (descend)
        {
            int ch[4];
            float chDist[4];
            int chCount = 0;
            if (node.children.x >= 0) { int c = node.children.x; ch[chCount] = c; chDist[chCount] = sceneNodeDistance(c); chCount++; }
            if (node.children.y >= 0) { int c = node.children.y; ch[chCount] = c; chDist[chCount] = sceneNodeDistance(c); chCount++; }
            if (node.children.z >= 0) { int c = node.children.z; ch[chCount] = c; chDist[chCount] = sceneNodeDistance(c); chCount++; }
            if (node.children.w >= 0) { int c = node.children.w; ch[chCount] = c; chDist[chCount] = sceneNodeDistance(c); chCount++; }
            for (int i = 1; i < chCount; i++)
            {
                int key = ch[i];
                float keyDist = chDist[i];
                int j = i - 1;
                while (j >= 0 && chDist[j] > keyDist)
                {
                    ch[j + 1] = ch[j];
                    chDist[j + 1] = chDist[j];
                    j--;
                }
                ch[j + 1] = key;
                chDist[j + 1] = keyDist;
            }
            for (int i = 0; i < chCount; i++)
            {
                stack[sp++] = ch[i];
            }
            continue;
        }
        if (!selectThis)
        {
            continue;
        }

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
            if (!parallel && emitted >= GPU_MAX_ITEMS_PER_PASS)
            {
                break;
            }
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
                uint cap = (passIndex == 0) ? uint(OPAQUE_CAP)
                        : ((passIndex == 1) ? uint(NOSSAO_CAP) : uint(TRANSPARENT_CAP));
                int remaining = int(min(count, cap));
                int recordBase = wrapperInfo.indexCountPad.y;
                int chunkOffset = 0;
                while (remaining > 0 && (parallel || emitted < GPU_MAX_ITEMS_PER_PASS))
                {
                    int chunkQuads = min(remaining, 32768);
                    DrawItem item;
                    item.modelOffsetSlot = int4(node.minCorner.x, select.player.z, node.minCorner.y,
                            int(uint(recordBase + chunkOffset) | 0x80000000u));
                    item.minIndexCount = int4(node.minCorner.x, aabbMinY, node.minCorner.y, chunkQuads * 6);
                    item.maxFlags = int4(node.minCorner.x + node.centerDetail.z, aabbMaxY, node.minCorner.y + node.centerDetail.z, 0);
                    selectEmit(items, visibleCount, countSlot, passBase, item, emitted, parallel);
                    remaining -= chunkQuads;
                    chunkOffset += chunkQuads;
                }
                int overflowRemaining = int(count) - int(min(count, cap));
                if (overflowRemaining > 0 && (parallel || emitted < GPU_MAX_ITEMS_PER_PASS))
                {
                    uint overflowBase = (*meshCounts)[uint(slot) * uint(MESH_SLOT_COUNTER_WORDS) + 3u + uint(passIndex)];
                    if (overflowBase != 0xFFFFFFFFu)
                    {
                        int overflowOffset = 0;
                        while (overflowRemaining > 0 && (parallel || emitted < GPU_MAX_ITEMS_PER_PASS))
                        {
                            int chunkQuads = min(overflowRemaining, 32768);
                            uint selector = SELECTOR_OVERFLOW
                                    | (uint(passIndex) << SELECTOR_OVERFLOW_PASS_SHIFT)
                                    | (overflowBase + uint(overflowOffset));
                            DrawItem item;
                            item.modelOffsetSlot = int4(node.minCorner.x, select.player.z, node.minCorner.y,
                                    int(selector));
                            item.minIndexCount = int4(node.minCorner.x, aabbMinY, node.minCorner.y, chunkQuads * 6);
                            item.maxFlags = int4(node.minCorner.x + node.centerDetail.z, aabbMaxY,
                                    node.minCorner.y + node.centerDetail.z, 0);
                            selectEmit(items, visibleCount, countSlot, passBase, item, emitted, parallel);
                            overflowRemaining -= chunkQuads;
                            overflowOffset += chunkQuads;
                        }
                    }
                }
            }
            else
            {
                int indexCount = int(wrapperSelector);
                DrawItem item;
                item.modelOffsetSlot = int4(node.minCorner.x, select.player.z, node.minCorner.y, wrapperInfo.indexCountPad.y);
                item.minIndexCount = int4(node.minCorner.x, aabbMinY, node.minCorner.y, indexCount);
                item.maxFlags = int4(node.minCorner.x + node.centerDetail.z, aabbMaxY, node.minCorner.y + node.centerDetail.z, 0);
                selectEmit(items, visibleCount, countSlot, passBase, item, emitted, parallel);
            }
        }
    }
    if (!parallel)
    {
        (*visibleCount)[countSlot] = uint(emitted);
    }
}
