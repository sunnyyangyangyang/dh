// Stage 2b: GPU parent update GLS1(d-1) -> GLS1(d).
// Pass 0 (64x64 threads, one per parent column): merge/copy into fixed-capacity scratch.
// Pass 1 (single thread): dataChanged detection, VISUALLY_EQUAL occlusion culling in CPU x/z order,
//                         prefix-scan column counts into the output GLS1 column table.
// Pass 2 (64x64 threads): copy scratch points into the output GLS1 point pool.
// Mirrors GpuLodSectionParentUpdater (which mirrors FullDataSourceV2.updateFromDataSource).

struct ParentUpdatePush
{
    uint2 parentBuf;   // existing parent GLS1 (valid when M_HAS_PARENT != 0)
    uint2 childBuf;    // child GLS1 section, one detail level finer
    uint2 outputBuf;   // output parent GLS1 (header/palettes seeded with expected layout)
    uint2 scratchBuf;  // 4096 fixed-capacity columns
    uint2 metaBuf;     // job metadata + palette remaps + output block flags
    uint pass;         // 0 merge/copy, 1 changed+cull+scan, 2 pack copy
    uint pad;
};
[[vk::push_constant]] ParentUpdatePush p;

static const uint M_HAS_PARENT = 0u;
static const uint M_CHILD_OFFSET_X = 1u;
static const uint M_CHILD_OFFSET_Z = 2u;
static const uint M_HEIGHT = 3u;
static const uint M_WORLD_COMPRESSION = 5u;
static const uint M_OLD_BLOCK_REMAP = 12u;
static const uint M_OLD_BIOME_REMAP = 13u;
static const uint M_CHILD_BLOCK_REMAP = 14u;
static const uint M_CHILD_BIOME_REMAP = 15u;
static const uint M_NEW_BLOCK_FLAGS = 16u;
static const uint M_OUTPUT_CAPACITY = 17u;

static const uint HEADER_WORDS = 32u;
static const uint COLUMN_COUNT = 4096u;
static const uint BLOCK_FLAG_AIR = 1u;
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

uint remapOldWord0(uint word0)
{
    uint blockIdx = word0 & 0xFFFFu;
    uint biomeIdx = (word0 >> 16) & 0xFFFFu;
    uint block = metaWord(metaWord(M_OLD_BLOCK_REMAP) + blockIdx) & 0xFFFFu;
    uint biome = metaWord(metaWord(M_OLD_BIOME_REMAP) + biomeIdx) & 0xFFFFu;
    return block | (biome << 16);
}
uint remapChildWord0(uint word0)
{
    uint blockIdx = word0 & 0xFFFFu;
    uint biomeIdx = (word0 >> 16) & 0xFFFFu;
    uint block = metaWord(metaWord(M_CHILD_BLOCK_REMAP) + blockIdx) & 0xFFFFu;
    uint biome = metaWord(metaWord(M_CHILD_BIOME_REMAP) + biomeIdx) & 0xFFFFu;
    return block | (biome << 16);
}

uint blockFlagsOf(uint blockIdx)
{
    return metaWord(metaWord(M_NEW_BLOCK_FLAGS) + blockIdx);
}
bool isAirId(uint id)
{
    return (blockFlagsOf(id & 0xFFFFu) & BLOCK_FLAG_AIR) != 0u;
}
bool isSeeThroughWord0(uint word0)
{
    uint flags = blockFlagsOf(word0 & 0xFFFFu);
    uint opacity = (flags >> 8) & 0x1Fu;
    return opacity < 16u || (flags & BLOCK_FLAG_FULL_BLOCK) == 0u;
}

int signedGen(uint v)
{
    v &= 0xFFu;
    return (v >= 128u) ? int(v) - 256 : int(v);
}

uint childTableOffset() { return childWord(15u); }
uint childPointsOffset() { return childWord(16u); }
uint childColumnCount(uint col)
{
    return childWord(childTableOffset() + col * 2u + 1u) & 0xFFFFu;
}
uint childColumnStart(uint col)
{
    return childWord(childTableOffset() + col * 2u);
}

uint parentTableOffset() { return parentWord(15u); }
uint parentPointsOffset() { return parentWord(16u); }
uint parentColumnCount(uint col)
{
    return parentWord(parentTableOffset() + col * 2u + 1u) & 0xFFFFu;
}
uint parentColumnStart(uint col)
{
    return parentWord(parentTableOffset() + col * 2u);
}

uint encodePoint(uint height, uint minYRel, uint blockLight, uint skyLight)
{
    return (height & 0xFFFu)
        | ((minYRel & 0xFFFu) << 12)
        | ((skyLight & 0xFu) << 24)
        | ((blockLight & 0xFu) << 28);
}

void copyOldColumnToScratch(uint column, uint scratchBase)
{
    if (metaWord(M_HAS_PARENT) == 0u)
    {
        scratchSet(scratchBase, 0u);
        scratchSet(scratchBase + 1u, 0u);
        return;
    }
    uint count = parentColumnCount(column);
    uint start = parentColumnStart(column);
    uint word1 = parentWord(parentTableOffset() + column * 2u + 1u);
    uint gen = (word1 >> 16) & 0xFFu;
    uint comp = (word1 >> 24) & 0xFFu;
    scratchSet(scratchBase, count);
    scratchSet(scratchBase + 1u, gen | (comp << 8u));
    for (uint k = 0u; k < count; k++)
    {
        uint w0 = remapOldWord0(parentWord(start + k * 2u));
        uint w1 = parentWord(start + k * 2u + 1u);
        scratchSet(scratchBase + 2u + k * 2u, w0);
        scratchSet(scratchBase + 3u + k * 2u, w1);
    }
}

void mergeFourColumnsToScratch(uint c0, uint c1, uint c2, uint c3, uint scratchBase)
{
    uint cols[4];
    cols[0] = c0;
    cols[1] = c1;
    cols[2] = c2;
    cols[3] = c3;
    uint capacity = metaWord(M_HEIGHT) + 2u;

    bool any = false;
    int startY = 0;
    int endY = 0;
    for (uint i = 0u; i < 4u; i++)
    {
        uint count = childColumnCount(cols[i]);
        uint start = childColumnStart(cols[i]);
        for (uint k = 0u; k < count; k++)
        {
            uint w1 = childWord(start + k * 2u + 1u);
            int bottom = int((w1 >> 12) & 0xFFFu);
            int top = bottom + int(w1 & 0xFFFu);
            if (!any || bottom < startY) { startY = bottom; }
            if (!any || top > endY) { endY = top; }
            any = true;
        }
    }
    if (!any || endY <= startY)
    {
        scratchSet(scratchBase, 0u);
        return;
    }

    int indices[4];
    for (uint i = 0u; i < 4u; i++)
    {
        indices[i] = int(childColumnCount(cols[i])) - 1;
    }
    uint ids[4];
    uint blockLights[4];
    uint skyLights[4];
    uint outCount = 0u;
    uint lastId = 0u;
    uint lastBlockLight = 0u;
    uint lastSkyLight = 0u;
    uint currentMinY = 0u;
    uint accumulatedHeight = 0u;

    for (int y = startY; y < endY; y++)
    {
        for (uint i = 0u; i < 4u; i++)
        {
            ids[i] = 0u;
            blockLights[i] = 0u;
            skyLights[i] = 0u;
            uint col = cols[i];
            int j = indices[i];
            uint start = childColumnStart(col);
            while (j >= 0)
            {
                uint w1 = childWord(start + uint(j) * 2u + 1u);
                int bottom = int((w1 >> 12) & 0xFFFu);
                int top = bottom + int(w1 & 0xFFFu);
                if (y >= top)
                {
                    j--;
                    continue;
                }
                if (y >= bottom && y < top)
                {
                    uint w0 = childWord(start + uint(j) * 2u);
                    ids[i] = remapChildWord0(w0);
                    blockLights[i] = (w1 >> 28) & 0xFu;
                    skyLights[i] = (w1 >> 24) & 0xFu;
                }
                break;
            }
            indices[i] = j;
        }

        uint value0 = ids[0];
        uint value1 = ids[1];
        uint value2 = ids[2];
        uint value3 = ids[3];
        uint count0 = 0u;
        uint count1 = 0u;
        uint count2 = 0u;
        uint count3 = 0u;
        for (uint i = 0u; i < 4u; i++)
        {
            uint value = ids[i];
            if (isAirId(value)) { continue; }
            if (value == value0) { count0++; }
            else if (value == value1) { count1++; }
            else if (value == value2) { count2++; }
            else { count3++; }
        }
        uint maxCount = max(count0, max(count1, max(count2, count3)));
        uint id;
        if (maxCount == count0) { id = value0; }
        else if (maxCount == count1) { id = value1; }
        else if (maxCount == count2) { id = value2; }
        else { id = value3; }

        uint sumB = 0u;
        uint countB = 0u;
        uint sumS = 0u;
        uint countS = 0u;
        for (uint i = 0u; i < 4u; i++)
        {
            if (ids[i] == id)
            {
                sumB += blockLights[i];
                countB++;
                sumS += skyLights[i];
                countS++;
            }
        }
        uint blockLight = (countB == 0u)
            ? ((blockLights[0] + blockLights[1] + blockLights[2] + blockLights[3]) / 4u)
            : (sumB / countB);
        uint skyLight = (countS == 0u)
            ? ((skyLights[0] + skyLights[1] + skyLights[2] + skyLights[3]) / 4u)
            : (sumS / countS);

        if (accumulatedHeight == 0u)
        {
            lastId = id;
            lastBlockLight = blockLight;
            lastSkyLight = skyLight;
            currentMinY = uint(y);
            accumulatedHeight = 1u;
        }
        else if (id != lastId || blockLight != lastBlockLight || skyLight != lastSkyLight)
        {
            if (outCount < capacity)
            {
                scratchSet(scratchBase + 2u + outCount * 2u, lastId);
                scratchSet(scratchBase + 3u + outCount * 2u, encodePoint(accumulatedHeight, currentMinY, lastBlockLight, lastSkyLight));
                outCount++;
            }
            lastId = id;
            lastBlockLight = blockLight;
            lastSkyLight = skyLight;
            currentMinY = uint(y);
            accumulatedHeight = 1u;
        }
        else
        {
            accumulatedHeight++;
        }
    }
    if (accumulatedHeight > 0u && outCount < capacity)
    {
        scratchSet(scratchBase + 2u + outCount * 2u, lastId);
        scratchSet(scratchBase + 3u + outCount * 2u, encodePoint(accumulatedHeight, currentMinY, lastBlockLight, lastSkyLight));
        outCount++;
    }
    // emitted bottom-up; GLS1 stores top-down
    for (uint i = 0u; i < outCount / 2u; i++)
    {
        uint a = scratchBase + 2u + i * 2u;
        uint b = scratchBase + 2u + (outCount - 1u - i) * 2u;
        uint aw0 = scratchGet(a);
        uint aw1 = scratchGet(a + 1u);
        uint bw0 = scratchGet(b);
        uint bw1 = scratchGet(b + 1u);
        scratchSet(a, bw0);
        scratchSet(a + 1u, bw1);
        scratchSet(b, aw0);
        scratchSet(b + 1u, aw1);
    }
    scratchSet(scratchBase, outCount);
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

bool updatedColumnDiffers(uint column)
{
    uint stride = columnStride();
    uint base = column * stride;
    uint newCount = scratchGet(base);
    uint oldCount = (metaWord(M_HAS_PARENT) == 0u) ? 0u : parentColumnCount(column);
    if (newCount != oldCount)
    {
        return true;
    }
    if (metaWord(M_HAS_PARENT) == 0u)
    {
        return false;
    }
    uint oldTable = parentWord(15u);
    uint oldStart = parentWord(oldTable + column * 2u);
    for (uint k = 0u; k < newCount; k++)
    {
        uint newW0 = scratchGet(base + 2u + k * 2u);
        uint newW1 = scratchGet(base + 3u + k * 2u);
        uint oldW0 = remapOldWord0(parentWord(oldStart + k * 2u));
        uint oldW1 = parentWord(oldStart + k * 2u + 1u);
        if (newW0 != oldW0 || newW1 != oldW1)
        {
            return true;
        }
    }
    return false;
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
    uint offX = metaWord(M_CHILD_OFFSET_X);
    uint offZ = metaWord(M_CHILD_OFFSET_Z);
    bool inQuadrant = (px >= offX && px < offX + 32u && pz >= offZ && pz < offZ + 32u);
    if (!inQuadrant)
    {
        copyOldColumnToScratch(column, scratchBase);
        return;
    }
    uint cx = (px - offX) * 2u;
    uint cz = (pz - offZ) * 2u;
    uint c0 = cx + cz * 64u;
    uint c1 = cx + (cz + 1u) * 64u;
    uint c2 = (cx + 1u) + cz * 64u;
    uint c3 = (cx + 1u) + (cz + 1u) * 64u;
    uint table = childTableOffset();
    uint w1a = childWord(table + c0 * 2u + 1u);
    uint w1b = childWord(table + c1 * 2u + 1u);
    uint w1c = childWord(table + c2 * 2u + 1u);
    uint w1d = childWord(table + c3 * 2u + 1u);
    int minGen = min(min(signedGen(w1a >> 16), signedGen(w1b >> 16)),
                     min(signedGen(w1c >> 16), signedGen(w1d >> 16)));
    uint maxComp = max(max((w1a >> 24) & 0xFFu, (w1b >> 24) & 0xFFu),
                       max((w1c >> 24) & 0xFFu, (w1d >> 24) & 0xFFu));
    uint oldGen = 0u;
    if (metaWord(M_HAS_PARENT) != 0u)
    {
        oldGen = (parentWord(parentTableOffset() + column * 2u + 1u) >> 16) & 0xFFu;
    }
    if (minGen == -1 && signedGen(oldGen) > 0)
    {
        copyOldColumnToScratch(column, scratchBase);
        return;
    }
    mergeFourColumnsToScratch(c0, c1, c2, c3, scratchBase);
    scratchSet(scratchBase + 1u, (uint(minGen) & 0xFFu) | ((maxComp & 0xFFu) << 8u));
}

groupshared uint gScanSum[1024];
groupshared int gScanMinGen[1024];
groupshared uint gScanMaxComp[1024];

void pass1(uint3 tid)
{
    uint px = tid.x;
    uint pz = tid.y;
    if (px >= 64u || pz >= 64u) { return; }
    uint col = px + pz * 64u;
    if (updatedColumnDiffers(col)) { markScratchFlag(); markDirtyNeighbors4(col); }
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
