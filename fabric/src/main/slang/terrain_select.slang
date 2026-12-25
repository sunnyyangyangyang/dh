#include "dh_gpu_types.slangh"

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

float nodeDistance(int nodeIndex)
{
    SceneNode node = getSceneNode(nodeIndex);
    float dx = float(node.centerDetail.x - select.player.x);
    float dz = float(node.centerDetail.y - select.player.y);
    return sqrt(dx * dx + dz * dz);
}

// Single-thread hierarchical LOD selection on the uploaded render-section tree.
// Same rules as LodQuadTree's recursion (non-zoomed):
//   - detail <= expected: render this node if it has uploaded buffers; otherwise descend.
//   - detail > expected: descend when all 4 children exist and are coverable; otherwise render
//     this node if it has buffers (fallback while finer sections are still loading), else descend.
// Selected nodes emit this pass's DrawItems in far-to-near order (required by the ordered
// transparent pass). Node flags live in minCorner.w: bit0 = has container, bit1 = childrenCover.
[shader("compute")]
[numthreads(1, 1, 1)]
void selectMain(uint3 dispatchThreadId : SV_DispatchThreadID)
{
    DescriptorHandle<RWStructuredBuffer<DrawItem>> items = (DescriptorHandle<RWStructuredBuffer<DrawItem>>)select.items;
    DescriptorHandle<RWStructuredBuffer<uint>> visibleCount = (DescriptorHandle<RWStructuredBuffer<uint>>)select.visibleCount;
    DescriptorHandle<StructuredBuffer<SceneNode>> scene = (DescriptorHandle<StructuredBuffer<SceneNode>>)select.scene;
    DescriptorHandle<StructuredBuffer<WrapperInfo>> wrappers = (DescriptorHandle<StructuredBuffer<WrapperInfo>>)select.wrappers;
    DescriptorHandle<StructuredBuffer<uint>> meshCounts = (DescriptorHandle<StructuredBuffer<uint>>)select.meshCounts;
    int roots[16];
    roots[0] = select.rootsA.x; roots[1] = select.rootsA.y; roots[2] = select.rootsA.z; roots[3] = select.rootsA.w;
    roots[4] = select.rootsB.x; roots[5] = select.rootsB.y; roots[6] = select.rootsB.z; roots[7] = select.rootsB.w;
    roots[8] = select.rootsC.x; roots[9] = select.rootsC.y; roots[10] = select.rootsC.z; roots[11] = select.rootsC.w;
    roots[12] = select.rootsD.x; roots[13] = select.rootsD.y; roots[14] = select.rootsD.z; roots[15] = select.rootsD.w;

    int rootCount = select.params1.w;
    // sort roots near -> far so the far ones are popped first from the LIFO stack
    for (int i = 1; i < rootCount; i++)
    {
        int key = roots[i];
        float keyDist = nodeDistance(key);
        int j = i - 1;
        while (j >= 0 && nodeDistance(roots[j]) > keyDist)
        {
            roots[j + 1] = roots[j];
            j--;
        }
        roots[j + 1] = key;
    }

    int stack[256];
    int sp = 0;
    for (int i = 0; i < rootCount; i++)
    {
        stack[sp++] = roots[i];
    }

    int passIndex = select.params0.w;
    int passBase = select.params0.y;
    int emitted = 0;
    while (sp > 0)
    {
        int nodeIndex = stack[--sp];
        SceneNode node = getSceneNode(nodeIndex);
        float dist = max(nodeDistance(nodeIndex), 0.0001);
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
            int chCount = 0;
            if (node.children.x >= 0) { ch[chCount++] = node.children.x; }
            if (node.children.y >= 0) { ch[chCount++] = node.children.y; }
            if (node.children.z >= 0) { ch[chCount++] = node.children.z; }
            if (node.children.w >= 0) { ch[chCount++] = node.children.w; }
            for (int i = 1; i < chCount; i++)
            {
                int key = ch[i];
                float keyDist = nodeDistance(key);
                int j = i - 1;
                while (j >= 0 && nodeDistance(ch[j]) > keyDist)
                {
                    ch[j + 1] = ch[j];
                    j--;
                }
                ch[j + 1] = key;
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
            if (emitted >= GPU_MAX_ITEMS_PER_PASS)
            {
                break;
            }
            int wrapperIndex = firstWrapper + w;
            WrapperInfo wrapperInfo = (*wrappers)[wrapperIndex];
            uint wrapperSelector = uint(wrapperInfo.indexCountPad.x);
            if ((wrapperSelector & 0x80000000u) != 0u)
            {
                // Stage 4b GPU mesh wrapper: bit 31 = arena record, x low bits = slot id,
                // y = record base index in the arena, quad count comes from the GPU mesh counter.
                // The shared DH index buffer covers at most 32768 quads per draw, so split larger
                // sections into multiple draws with consecutive arena record ranges. Records
                // beyond the compact primary cap live in the per-pass overflow arena and are
                // emitted as extra draws after the primary range (bit30 selector).
                int slot = int(wrapperSelector & 0x7FFFFFFFu);
                uint count = (*meshCounts)[uint(slot) * 8u + uint(passIndex)];
                if (count == 0u) { continue; }
                uint cap = (passIndex == 0) ? uint(OPAQUE_CAP)
                        : ((passIndex == 1) ? uint(NOSSAO_CAP) : uint(TRANSPARENT_CAP));
                int remaining = int(min(count, cap));
                int recordBase = wrapperInfo.indexCountPad.y;
                int chunkOffset = 0;
                while (remaining > 0 && emitted < GPU_MAX_ITEMS_PER_PASS)
                {
                    int chunkQuads = min(remaining, 32768);
                    DrawItem item;
                    item.modelOffsetSlot = int4(node.minCorner.x, select.player.z, node.minCorner.y,
                            int(uint(recordBase + chunkOffset) | 0x80000000u));
                    item.minIndexCount = int4(node.minCorner.x, select.player.z, node.minCorner.y, chunkQuads * 6);
                    item.maxFlags = int4(node.minCorner.x + node.centerDetail.z, select.player.w, node.minCorner.y + node.centerDetail.z, 0);
                    (*items)[passBase + emitted] = item;
                    emitted++;
                    remaining -= chunkQuads;
                    chunkOffset += chunkQuads;
                }
                int overflowRemaining = int(count) - int(min(count, cap));
                if (overflowRemaining > 0 && emitted < GPU_MAX_ITEMS_PER_PASS)
                {
                    uint overflowBase = (*meshCounts)[uint(slot) * 8u + 3u + uint(passIndex)];
                    if (overflowBase != 0xFFFFFFFFu)
                    {
                        int overflowOffset = 0;
                        while (overflowRemaining > 0 && emitted < GPU_MAX_ITEMS_PER_PASS)
                        {
                            int chunkQuads = min(overflowRemaining, 32768);
                            uint selector = SELECTOR_OVERFLOW
                                    | (uint(passIndex) << SELECTOR_OVERFLOW_PASS_SHIFT)
                                    | (overflowBase + uint(overflowOffset));
                            DrawItem item;
                            item.modelOffsetSlot = int4(node.minCorner.x, select.player.z, node.minCorner.y,
                                    int(selector));
                            item.minIndexCount = int4(node.minCorner.x, select.player.z, node.minCorner.y, chunkQuads * 6);
                            item.maxFlags = int4(node.minCorner.x + node.centerDetail.z, select.player.w,
                                    node.minCorner.y + node.centerDetail.z, 0);
                            (*items)[passBase + emitted] = item;
                            emitted++;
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
                item.minIndexCount = int4(node.minCorner.x, select.player.z, node.minCorner.y, indexCount);
                item.maxFlags = int4(node.minCorner.x + node.centerDetail.z, select.player.w, node.minCorner.y + node.centerDetail.z, 0);
                (*items)[passBase + emitted] = item;
                emitted++;
            }
        }
    }
    (*visibleCount)[3u + select.params0.z] = uint(emitted);
}
