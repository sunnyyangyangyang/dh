// Stage 2c: GPU child update GLS1(d+1) -> GLS1(d), mirroring
// FullDataSourceV2.downsampleFromOneAboveDetailLevel via updateFromDataSource.
// Pass 0 (64x64 threads): per child column, copy mapped parent column if the existing child column is empty,
//                         else preserve the existing child column; always set genStep=DOWN_SAMPLED and
//                         compression=parent column compression.
// Pass 1 (single thread): dataChanged (any empty child column), occlusion culling in CPU x/z order,
//                         prefix-scan column counts into output GLS1 column table.
// Pass 2 (64x64 threads): copy scratch points into output point pool.

struct ChildUpdatePush
{
    uint2 parentBuf;   // parent GLS1 (one detail level coarser)
    uint2 childBuf;    // existing child GLS1 (valid when M_HAS_CHILD != 0)
    uint2 outputBuf;   // output child GLS1 (header/palettes seeded with expected layout)
    uint2 scratchBuf;  // 4096 fixed-capacity columns
    uint2 metaBuf;     // job metadata + palette remaps + output block flags
    uint pass;
    uint pad;
};
[[vk::push_constant]] ChildUpdatePush p;

static const uint M_HAS_CHILD = 0u;
static const uint M_PARENT_OFFSET_X = 1u;
static const uint M_PARENT_OFFSET_Z = 2u;
static const uint M_HEIGHT = 3u;
static const uint M_WORLD_COMPRESSION = 5u;
static const uint M_OLD_CHILD_BLOCK_REMAP = 12u;
static const uint M_OLD_CHILD_BIOME_REMAP = 13u;
static const uint M_PARENT_BLOCK_REMAP = 14u;
static const uint M_PARENT_BIOME_REMAP = 15u;
static const uint M_NEW_BLOCK_FLAGS = 16u;
static const uint M_OUTPUT_CAPACITY = 17u;

static const uint COLUMN_COUNT = 4096u;
static const uint BLOCK_FLAG_FULL_BLOCK = 0x20u;

uint metaWord(uint i)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.metaBuf;
    return (*b)[i];
}
uint parentWord(uint i)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.parentBuf;
    return (*b)[i];
}
uint childWord(uint i)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.childBuf;
    return (*b)[i];
}
uint outGet(uint i)
{
    DescriptorHandle<RWStructuredBuffer<uint>> b = (DescriptorHandle<RWStructuredBuffer<uint>>)p.outputBuf;
    return (*b)[i];
}
void outSet(uint i, uint v)
{
    DescriptorHandle<RWStructuredBuffer<uint>> b = (DescriptorHandle<RWStructuredBuffer<uint>>)p.outputBuf;
    (*b)[i] = v;
}
uint scratchGet(uint i)
{
    DescriptorHandle<RWStructuredBuffer<uint>> b = (DescriptorHandle<RWStructuredBuffer<uint>>)p.scratchBuf;
    return (*b)[i];
}
void scratchSet(uint i, uint v)
{
    DescriptorHandle<RWStructuredBuffer<uint>> b = (DescriptorHandle<RWStructuredBuffer<uint>>)p.scratchBuf;
    (*b)[i] = v;
}

uint columnStride()
{
    return 2u + 2u * (metaWord(M_HEIGHT) + 2u);
}

uint remapOldChildWord0(uint word0)
{
    uint blockIdx = word0 & 0xFFFFu;
    uint biomeIdx = (word0 >> 16) & 0xFFFFu;
    uint block = metaWord(metaWord(M_OLD_CHILD_BLOCK_REMAP) + blockIdx) & 0xFFFFu;
    uint biome = metaWord(metaWord(M_OLD_CHILD_BIOME_REMAP) + biomeIdx) & 0xFFFFu;
    return block | (biome << 16);
}
uint remapParentWord0(uint word0)
{
    uint blockIdx = word0 & 0xFFFFu;
    uint biomeIdx = (word0 >> 16) & 0xFFFFu;
    uint block = metaWord(metaWord(M_PARENT_BLOCK_REMAP) + blockIdx) & 0xFFFFu;
    uint biome = metaWord(metaWord(M_PARENT_BIOME_REMAP) + biomeIdx) & 0xFFFFu;
    return block | (biome << 16);
}

uint blockFlagsOf(uint blockIdx)
{
    return metaWord(metaWord(M_NEW_BLOCK_FLAGS) + blockIdx);
}
bool isSeeThroughWord0(uint word0)
{
    uint flags = blockFlagsOf(word0 & 0xFFFFu);
    uint opacity = (flags >> 8) & 0x1Fu;
    return opacity < 16u || (flags & BLOCK_FLAG_FULL_BLOCK) == 0u;
}

uint childTableOffset() { return childWord(15u); }
uint parentTableOffset() { return parentWord(15u); }

bool childColumnEmpty(uint col)
{
    if (metaWord(M_HAS_CHILD) == 0u)
    {
        return true;
    }
    uint table = childTableOffset();
    uint count = childWord(table + col * 2u + 1u) & 0xFFFFu;
    if (count == 0u)
    {
        return true;
    }
    uint start = childWord(table + col * 2u);
    for (uint k = 0u; k < count; k++)
    {
        uint w0 = childWord(start + k * 2u);
        uint w1 = childWord(start + k * 2u + 1u);
        if (w0 != 0u || w1 != 0u)
        {
            return false;
        }
    }
    return true;
}

int checkOcclusionScratch(uint centerWord1, uint adjacentCol, int adjacentIndex)
{
    uint adjBase = adjacentCol * columnStride();
    int adjacentCount = int(scratchGet(adjBase));
    if (adjacentCount == 0)
    {
        return ~adjacentIndex;
    }
    if (adjacentCount == 1 && scratchGet(adjBase + 2u) == 0u && scratchGet(adjBase + 3u) == 0u)
    {
        return ~adjacentIndex;
    }
    uint centerBottom = (centerWord1 >> 12) & 0xFFFu;
    uint centerTop = centerBottom + (centerWord1 & 0xFFFu);
    for (; adjacentIndex >= 0; adjacentIndex--)
    {
        uint a0 = scratchGet(adjBase + 2u + uint(adjacentIndex) * 2u);
        uint a1 = scratchGet(adjBase + 3u + uint(adjacentIndex) * 2u);
        uint adjacentTop = ((a1 >> 12) & 0xFFFu) + (a1 & 0xFFFu);
        if (adjacentTop <= centerBottom)
        {
            continue;
        }
        else if (isSeeThroughWord0(a0))
        {
            return ~adjacentIndex;
        }
        else if (adjacentTop >= centerTop)
        {
            return adjacentIndex;
        }
    }
    return ~adjacentIndex;
}

uint scratchFlagIndex() { return COLUMN_COUNT * columnStride(); }
void markScratchFlag()
{
    DescriptorHandle<RWStructuredBuffer<uint>> b = (DescriptorHandle<RWStructuredBuffer<uint>>)p.scratchBuf;
    InterlockedOr((*b)[scratchFlagIndex()], 1u);
}


uint scratchDirtyBase() { return scratchFlagIndex() + 1u; }
void markDirtyColumn(uint col)
{
    DescriptorHandle<RWStructuredBuffer<uint>> b = (DescriptorHandle<RWStructuredBuffer<uint>>)p.scratchBuf;
    InterlockedOr((*b)[scratchDirtyBase() + (col >> 5)], 1u << (col & 31u));
}
bool isDirtyColumn(uint col)
{
    return ((scratchGet(scratchDirtyBase() + (col >> 5)) >> (col & 31u)) & 1u) != 0u;
}
void markDirtyNeighbors4(uint col)
{
    uint x = col & 63u;
    uint z = col >> 6;
    markDirtyColumn(col);
    if (x > 0u) { markDirtyColumn(col - 1u); }
    if (x < 63u) { markDirtyColumn(col + 1u); }
    if (z > 0u) { markDirtyColumn(col - 64u); }
    if (z < 63u) { markDirtyColumn(col + 64u); }
}


bool cullColumn(uint centerCol)
{
    uint stride = columnStride();
    uint x = centerCol & 63u;
    uint z = centerCol >> 6;
    uint centerBase = centerCol * stride;
    bool changed = false;
    int centerCount = int(scratchGet(centerBase));
    if (centerCount <= 1)
    {
        return false;
    }
    if (x == 0u || x == 63u || z == 0u || z == 63u)
    {
        return false;
    }
            uint posXCol = (x + 1u) + z * 64u;
            uint negXCol = (x - 1u) + z * 64u;
            uint posZCol = x + (z + 1u) * 64u;
            uint negZCol = x + (z - 1u) * 64u;
            int posXCount = int(scratchGet(posXCol * stride));
            int negXCount = int(scratchGet(negXCol * stride));
            int posZCount = int(scratchGet(posZCol * stride));
            int negZCount = int(scratchGet(negZCol * stride));
            if (posXCount == 0 || negXCount == 0 || posZCount == 0 || negZCount == 0)
            {
                return false;
            }
            int posXIndex = posXCount - 1;
            int negXIndex = negXCount - 1;
            int posZIndex = posZCount - 1;
            int negZIndex = negZCount - 1;
            for (int centerIndex = centerCount - 1; centerIndex >= 0; centerIndex--)
            {
                uint centerWord0 = scratchGet(centerBase + 2u + uint(centerIndex) * 2u);
                uint centerWord1 = scratchGet(centerBase + 3u + uint(centerIndex) * 2u);
                if (isSeeThroughWord0(centerWord0))
                {
                    continue;
                }
                if (centerIndex == 0 || isSeeThroughWord0(scratchGet(centerBase + 2u + uint(centerIndex - 1) * 2u)))
                {
                    continue;
                }
                if (centerIndex + 1 < centerCount && isSeeThroughWord0(scratchGet(centerBase + 2u + uint(centerIndex + 1) * 2u)))
                {
                    continue;
                }
                if (centerIndex + 1 == centerCount)
                {
                    continue;
                }
                posXIndex = checkOcclusionScratch(centerWord1, posXCol, posXIndex);
                if (posXIndex < 0) { posXIndex = ~posXIndex; continue; }
                negXIndex = checkOcclusionScratch(centerWord1, negXCol, negXIndex);
                if (negXIndex < 0) { negXIndex = ~negXIndex; continue; }
                posZIndex = checkOcclusionScratch(centerWord1, posZCol, posZIndex);
                if (posZIndex < 0) { posZIndex = ~posZIndex; continue; }
                negZIndex = checkOcclusionScratch(centerWord1, negZCol, negZIndex);
                if (negZIndex < 0) { negZIndex = ~negZIndex; continue; }
                uint removedBottom = (centerWord1 >> 12) & 0xFFFu;
                uint removedHeight = centerWord1 & 0xFFFu;
                for (uint k = uint(centerIndex); k < uint(centerCount - 1); k++)
                {
                    uint dst = centerBase + 2u + k * 2u;
                    uint src = dst + 2u;
                    scratchSet(dst, scratchGet(src));
                    scratchSet(dst + 1u, scratchGet(src + 1u));
                }
                uint aboveIdx = uint(centerIndex - 1);
                uint aboveW1Index = centerBase + 3u + aboveIdx * 2u;
                uint aboveWord1 = scratchGet(aboveW1Index);
                uint newHeight = removedHeight + (aboveWord1 & 0xFFFu);
                uint newWord1 = (newHeight & 0xFFFu)
                    | ((removedBottom & 0xFFFu) << 12)
                    | (aboveWord1 & 0xFF000000u);
                scratchSet(aboveW1Index, newWord1);
                centerCount--;
                scratchSet(centerBase, uint(centerCount));
                changed = true;
            }
    return changed;
}
void pass0(uint3 tid)
{
    uint px = tid.x;
    uint pz = tid.y;
    if (px >= 64u || pz >= 64u)
    {
        return;
    }
    if (px == 0u && pz == 0u) { scratchSet(scratchFlagIndex(), 0u); }
    if (pz < 2u) { scratchSet(scratchDirtyBase() + pz * 64u + px, 0u); }
    uint column = px + pz * 64u;
    uint stride = columnStride();
    uint scratchBase = column * stride;
    uint offX = metaWord(M_PARENT_OFFSET_X);
    uint offZ = metaWord(M_PARENT_OFFSET_Z);
    uint parentCol = ((px >> 1) + offX) + ((pz >> 1) + offZ) * 64u;
    uint parentTable = parentTableOffset();
    uint parentWord1 = parentWord(parentTable + parentCol * 2u + 1u);
    uint parentComp = (parentWord1 >> 24) & 0xFFu;
    uint count = 0u;
    if (childColumnEmpty(column))
    {
        count = parentWord(parentTable + parentCol * 2u + 1u) & 0xFFFFu;
        uint start = parentWord(parentTable + parentCol * 2u);
        for (uint k = 0u; k < count; k++)
        {
            uint w0 = remapParentWord0(parentWord(start + k * 2u));
            uint w1 = parentWord(start + k * 2u + 1u);
            scratchSet(scratchBase + 2u + k * 2u, w0);
            scratchSet(scratchBase + 3u + k * 2u, w1);
        }
    }
    else
    {
        uint table = childTableOffset();
        count = childWord(table + column * 2u + 1u) & 0xFFFFu;
        uint start = childWord(table + column * 2u);
        for (uint k = 0u; k < count; k++)
        {
            uint w0 = remapOldChildWord0(childWord(start + k * 2u));
            uint w1 = childWord(start + k * 2u + 1u);
            scratchSet(scratchBase + 2u + k * 2u, w0);
            scratchSet(scratchBase + 3u + k * 2u, w1);
        }
    }
    scratchSet(scratchBase, count);
    scratchSet(scratchBase + 1u, 0xFFu | (parentComp << 8u));
}

groupshared uint gScanSum[1024];
groupshared int gScanMinGen[1024];
groupshared uint gScanMaxComp[1024];

bool updatedChildColumnDiffers(uint column)
{
    uint stride = columnStride();
    uint base = column * stride;
    uint newCount = scratchGet(base);
    uint oldCount = 0u;
    if (metaWord(M_HAS_CHILD) != 0u)
    {
        oldCount = childWord(childTableOffset() + column * 2u + 1u) & 0xFFFFu;
    }
    if (newCount != oldCount)
    {
        return true;
    }
    if (metaWord(M_HAS_CHILD) == 0u)
    {
        return false;
    }
    uint oldStart = childWord(childTableOffset() + column * 2u);
    for (uint k = 0u; k < newCount; k++)
    {
        uint newW0 = scratchGet(base + 2u + k * 2u);
        uint newW1 = scratchGet(base + 3u + k * 2u);
        uint oldW0 = remapOldChildWord0(childWord(oldStart + k * 2u));
        uint oldW1 = childWord(oldStart + k * 2u + 1u);
        if (newW0 != oldW0 || newW1 != oldW1)
        {
            return true;
        }
    }
    return false;
}

void pass1(uint3 tid)
{
    uint px = tid.x;
    uint pz = tid.y;
    if (px >= 64u || pz >= 64u) { return; }
    uint col = px + pz * 64u;
    if (updatedChildColumnDiffers(col)) { markScratchFlag(); markDirtyNeighbors4(col); }
}

void pass2(uint3 tid)
{
    // Culling a column depends only on its negX/negZ neighbors (processed earlier in CPU
    // x-outer/z-inner order) and never on posX/posZ. Processing anti-diagonals
    // (x + z = const) in order, with all columns of one diagonal in parallel, therefore
    // produces exactly the same result as the CPU's sequential order.
    uint t = tid.x + tid.y * 32u;
    if (scratchGet(scratchFlagIndex()) == 0u) { return; }
    if (metaWord(M_WORLD_COMPRESSION) == 0u) { return; }
    for (uint s = 0u; s <= 126u; s++)
    {
        if (t < 64u)
        {
            uint z = t;
            if (z <= s)
            {
                uint x = s - z;
                if (x < 64u)
                {
                    uint col = x + z * 64u;
                    if (isDirtyColumn(col))
                    {
                        if (cullColumn(col))
                        {
                            if (x < 63u) { markDirtyColumn(col + 1u); }
                            if (z < 63u) { markDirtyColumn(col + 64u); }
                        }
                    }
                }
            }
        }
        GroupMemoryBarrierWithGroupSync();
    }
}

void pass3(uint3 tid)
{
    uint t = tid.x + tid.y * 32u;
    uint stride = columnStride();
    uint baseCol = t * 4u;
    uint sum = 0u;
    int lmin = 1000;
    uint lmax = 0u;
    for (uint k = 0u; k < 4u; k++)
    {
        uint col = baseCol + k;
        uint base = col * stride;
        uint count = scratchGet(base) & 0xFFFFu;
        uint gc = scratchGet(base + 1u);
        uint gen = gc & 0xFFu;
        uint comp = (gc >> 8) & 0xFFu;
        sum += count;
        int sg = (gen >= 128u) ? int(gen) - 256 : int(gen);
        if (sg < lmin) { lmin = sg; }
        if (comp > lmax) { lmax = comp; }
    }
    gScanSum[t] = sum;
    gScanMinGen[t] = lmin;
    gScanMaxComp[t] = lmax;
    GroupMemoryBarrierWithGroupSync();
    if (t == 0u)
    {
        uint running = 0u;
        int mg = 1000;
        uint mc = 0u;
        for (uint i = 0u; i < 1024u; i++)
        {
            uint s = gScanSum[i];
            gScanSum[i] = running;
            running += s;
            if (gScanMinGen[i] < mg) { mg = gScanMinGen[i]; }
            if (gScanMaxComp[i] > mc) { mc = gScanMaxComp[i]; }
        }
        uint points = outGet(16u);
        uint newFlags = outGet(2u) & ~1u;
        outSet(2u, newFlags | (running == 0u ? 1u : 0u));
        outSet(9u, running);
        outSet(17u, points + running * 2u);
        outSet(18u, uint(mg) & 0xFFu);
        outSet(19u, mc);
    }
    GroupMemoryBarrierWithGroupSync();
    uint running = gScanSum[t];
    uint outTable = outGet(15u);
    uint outPoints = outGet(16u);
    for (uint k = 0u; k < 4u; k++)
    {
        uint col = baseCol + k;
        uint base = col * stride;
        uint count = scratchGet(base) & 0xFFFFu;
        uint gc = scratchGet(base + 1u);
        uint gen = gc & 0xFFu;
        uint comp = (gc >> 8) & 0xFFu;
        outSet(outTable + col * 2u, outPoints + running * 2u);
        outSet(outTable + col * 2u + 1u, (count & 0xFFFFu) | (gen << 16) | (comp << 24));
        running += count;
    }
}

void pass4(uint3 tid)
{
    uint px = tid.x;
    uint pz = tid.y;
    if (px >= 64u || pz >= 64u)
    {
        return;
    }
    uint column = px + pz * 64u;
    uint stride = columnStride();
    uint base = column * stride;
    uint count = scratchGet(base) & 0xFFFFu;
    uint start = outGet(outGet(15u) + column * 2u);
    uint capacity = metaWord(M_OUTPUT_CAPACITY);
    for (uint k = 0u; k < count; k++)
    {
        uint pos = start + k * 2u;
        if (pos + 1u >= capacity)
        {
            return;
        }
        outSet(pos, scratchGet(base + 2u + k * 2u));
        outSet(pos + 1u, scratchGet(base + 3u + k * 2u));
    }
}

[shader("compute")]
[numthreads(32, 32, 1)]
void main(uint3 tid : SV_DispatchThreadID)
{
    if (p.pass == 0u) { pass0(tid); }
    else if (p.pass == 1u) { pass1(tid); }
    else if (p.pass == 2u) { pass2(tid); }
    else if (p.pass == 3u) { pass3(tid); }
    else if (p.pass == 4u) { pass4(tid); }
}
