// Stage 1: GPU finest-LOD column builder from a RawChunkPayload v1 (RCP1).
// Mirrors GpuChunkColumnBuilder.java / LodDataBuilder.createFromChunk. Output is GCL1
// per-column fixed-capacity scratch. 32-bit math only (no int64).

struct ChunkLodPush
{
    uint2 inputBuf;   // RawChunkPayload words
    uint2 outputBuf;  // GCL1 output words
    uint inputBase;
    uint outputBase;
    uint pad0;
    uint pad1;
};
[[vk::push_constant]] ChunkLodPush p;

static const int P_H_MIN_Y = 5;
static const int P_H_HEIGHT = 6;
static const int P_H_SECTION_COUNT = 7;
static const int P_H_BLOCK_BITS = 10;
static const int P_H_BIOME_BITS = 11;
static const int P_H_BLOCK_FLAGS_OFFSET = 12;
static const int P_H_SECTION_TABLE_OFFSET = 15;
static const int P_H_TOP_HEIGHTS_OFFSET = 16;
static const int P_H_TOP_BIOMES_OFFSET = 17;

static const uint ABSENT = 0xFFFFFFFFu;
static const uint OUT_HEADER_WORDS = 8u;
static const uint OUT_H_POINT_CAPACITY = 5u;
static const uint BLOCK_FLAG_AIR = 1u;
static const uint BLOCK_FLAG_SOLID = 2u;
static const uint BLOCK_FLAG_LIQUID = 4u;

uint inWord(uint index)
{
    DescriptorHandle<StructuredBuffer<uint>> buf = (DescriptorHandle<StructuredBuffer<uint>>)p.inputBuf;
    return (*buf)[p.inputBase + index];
}

void outSet(uint index, uint value)
{
    DescriptorHandle<RWStructuredBuffer<uint>> buf = (DescriptorHandle<RWStructuredBuffer<uint>>)p.outputBuf;
    (*buf)[p.outputBase + index] = value;
}

uint outGet(uint index)
{
    DescriptorHandle<RWStructuredBuffer<uint>> buf = (DescriptorHandle<RWStructuredBuffer<uint>>)p.outputBuf;
    return (*buf)[p.outputBase + index];
}

int pMinY() { return int(inWord(P_H_MIN_Y)); }
int pMaxY() { return pMinY() + int(inWord(P_H_HEIGHT)); }

uint pTopHeightRel(uint column)
{
    uint base = inWord(P_H_TOP_HEIGHTS_OFFSET);
    uint word = inWord(base + (column >> 1));
    return ((column & 1u) == 0u) ? (word & 0xFFFFu) : (word >> 16);
}

uint pTopBiome(uint column)
{
    uint base = inWord(P_H_TOP_BIOMES_OFFSET);
    uint word = inWord(base + (column >> 1));
    return ((column & 1u) == 0u) ? (word & 0xFFFFu) : (word >> 16);
}

uint pSectionOffset(uint section, uint slot)
{
    uint table = inWord(P_H_SECTION_TABLE_OFFSET);
    return inWord(table + section * 4u + slot);
}

uint pReadPacked(uint baseWord, uint bits, uint index)
{
    uint bit = index * bits;
    uint wordIndex = baseWord + (bit >> 5);
    uint bitOffset = bit & 31u;
    uint value = inWord(wordIndex) >> bitOffset;
    if (bitOffset + bits > 32u)
    {
        value |= inWord(wordIndex + 1u) << (32u - bitOffset);
    }
    return value & ((1u << bits) - 1u);
}

uint pBlockIndex(int x, int y, int z)
{
    int minY = pMinY();
    int maxY = pMaxY();
    if (y < minY || y >= maxY) return 0u;
    uint rel = uint(y - minY);
    uint section = rel >> 4;
    uint localY = rel & 15u;
    uint offset = pSectionOffset(section, 0u);
    if (offset == ABSENT) return 0u;
    uint index = uint(x & 15) | (uint(z & 15) << 4) | (localY << 8);
    return pReadPacked(offset, inWord(P_H_BLOCK_BITS), index);
}

// Reproduces ChunkWrapper.getBiome on MC 26.4.1: quart coords are passed to
// ChunkAccess.getBiome (block-coord semantics), so the sampled section is
// (y>>2)>>4 and the local cell Y is (y>>2)&3.
uint pBiomeIndex(int x, int y, int z, uint column)
{
    int minY = pMinY();
    int maxY = pMaxY();
    if (y >= maxY || y < minY) return pTopBiome(column);
    int qy = y >> 2;
    qy = max(qy, minY);
    qy = min(qy, maxY - 1);
    uint section = uint((qy >> 4) - (minY >> 4));
    uint cellY = uint(qy & 3);
    uint offset = pSectionOffset(section, 1u);
    if (offset == ABSENT) return 0u;
    uint cellIndex = (uint(x & 15) >> 2) | ((uint(z & 15) >> 2) << 2) | (cellY << 4);
    return pReadPacked(offset, inWord(P_H_BIOME_BITS), cellIndex);
}

uint pLight(int x, int y, int z, bool blockLight)
{
    int minY = pMinY();
    int maxY = pMaxY();
    if (y >= maxY) return blockLight ? 0u : 15u;
    if (y < minY) return 0u;
    uint rel = uint(y - minY);
    uint section = rel >> 4;
    uint localY = rel & 15u;
    uint offset = pSectionOffset(section, blockLight ? 2u : 3u);
    if (offset == ABSENT) return 0u;
    uint slice = uint(z & 15) * 16u + uint(x & 15);
    uint word = inWord(offset + slice * 2u + (localY >> 3));
    return (word >> ((localY & 7u) * 4u)) & 15u;
}

uint pBlockFlags(uint blockIndex)
{
    return inWord(inWord(P_H_BLOCK_FLAGS_OFFSET) + blockIndex);
}
bool pIsAir(uint blockIndex) { return (pBlockFlags(blockIndex) & BLOCK_FLAG_AIR) != 0u; }
bool pIsSolid(uint blockIndex) { return (pBlockFlags(blockIndex) & BLOCK_FLAG_SOLID) != 0u; }
bool pIsLiquid(uint blockIndex) { return (pBlockFlags(blockIndex) & BLOCK_FLAG_LIQUID) != 0u; }
uint pOpacity(uint blockIndex) { return (pBlockFlags(blockIndex) >> 8) & 0x1Fu; }

uint writePoint(uint base, uint capacity, uint count, uint blockIndex, uint biomeIndex,
        uint height, uint minYRel, uint blockLight, uint skyLight)
{
    if (count >= capacity) return count; // CPU reference throws; GPU stops safely
    uint pos = base + 1u + count * 2u;
    outSet(pos, (blockIndex & 0xFFFFu) | ((biomeIndex & 0xFFFFu) << 16));
    outSet(pos + 1u, (height & 0xFFFu)
            | ((minYRel & 0xFFFu) << 12)
            | ((skyLight & 0xFu) << 24)
            | ((blockLight & 0xFu) << 28));
    return count + 1u;
}

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 tid : SV_DispatchThreadID)
{
    int x = int(tid.x);
    int z = int(tid.y);
    if (x >= 16 || z >= 16) return;

    int minY = pMinY();
    int maxY = pMaxY();
    uint column = uint(x) + uint(z) * 16u;
    uint capacity = outGet(OUT_H_POINT_CAPACITY);
    uint base = OUT_HEADER_WORDS + column * (1u + 2u * capacity);
    uint count = 0u;

    int y = minY + int(pTopHeightRel(column));
    uint block = pBlockIndex(x, y, z);
    while (!pIsAir(block) && y < maxY)
    {
        y++;
        block = pBlockIndex(x, y, z);
    }

    uint currentBlock = 0u;
    uint currentBiome = pTopBiome(column);
    uint blockLight = 0u;
    uint skyLight = 15u;
    int lastY = maxY;
    bool forceSingleBlock = false;

    for (; y >= minY; y--)
    {
        uint newBiome = pBiomeIndex(x, y, z, column);
        uint newBlock = pBlockIndex(x, y, z);
        uint newBlockLight = pLight(x, y + 1, z, true);
        uint newSkyLight = pLight(x, y + 1, z, false);
        if (newBiome != currentBiome || newBlock != currentBlock || forceSingleBlock)
        {
            forceSingleBlock = !pIsAir(currentBlock) && !pIsSolid(currentBlock)
                    && !pIsLiquid(currentBlock) && pOpacity(currentBlock) != 16u;
            count = writePoint(base, capacity, count, currentBlock, currentBiome,
                    uint(lastY - y), uint(y + 1 - minY), blockLight, skyLight);
            currentBiome = newBiome;
            currentBlock = newBlock;
            blockLight = newBlockLight;
            skyLight = newSkyLight;
            lastY = y;
        }
    }
    count = writePoint(base, capacity, count, currentBlock, currentBiome,
            uint(lastY - y), uint(y + 1 - minY), blockLight, skyLight);
    outSet(base, count);
}
