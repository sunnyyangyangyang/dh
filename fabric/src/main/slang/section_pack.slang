// Stage 2a: pack 16 GCL1 chunk column outputs (4x4 chunks) into one GLS1 GpuLodSection.
// Pass 0 (one thread): prefix-scan column counts, write GLS1 column table + point count/totalWords.
// Pass 1 (256 threads x 16 columns): remap chunk palette indices to section palette and copy points.

struct SectionPackPush
{
    uint2 scratchBuf;  // 16 x GCL1 fixed-capacity chunk outputs
    uint2 outputBuf;   // GLS1 section words
    uint2 metaBuf;     // job metadata + remap tables
    uint pass;         // 0 = scan, 1 = remap/copy
    uint pad;
};
[[vk::push_constant]] SectionPackPush p;

static const uint M_HEIGHT = 2u;
static const uint M_GEN_STEP = 3u;
static const uint M_COMPRESSION = 4u;
static const uint M_CHUNK_TABLE = 8u;

uint scratchWord(uint index)
{
    DescriptorHandle<StructuredBuffer<uint>> buf = (DescriptorHandle<StructuredBuffer<uint>>)p.scratchBuf;
    return (*buf)[index];
}
uint metaWord(uint index)
{
    DescriptorHandle<StructuredBuffer<uint>> buf = (DescriptorHandle<StructuredBuffer<uint>>)p.metaBuf;
    return (*buf)[index];
}
uint outGet(uint index)
{
    DescriptorHandle<RWStructuredBuffer<uint>> buf = (DescriptorHandle<RWStructuredBuffer<uint>>)p.outputBuf;
    return (*buf)[index];
}
void outSet(uint index, uint value)
{
    DescriptorHandle<RWStructuredBuffer<uint>> buf = (DescriptorHandle<RWStructuredBuffer<uint>>)p.outputBuf;
    (*buf)[index] = value;
}

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 tid : SV_DispatchThreadID)
{
    uint capacity = metaWord(M_HEIGHT) + 2u;
    uint columnTable = outGet(15u);
    uint pointsOffset = outGet(16u);

    if (p.pass == 0u)
    {
        if (tid.x != 0u || tid.y != 0u) return;
        uint genStep = metaWord(M_GEN_STEP) & 0xFFu;
        uint compression = metaWord(M_COMPRESSION) & 0xFFu;
        uint total = 0u;
        for (uint cz = 0u; cz < 64u; cz++)
        {
            for (uint cx = 0u; cx < 64u; cx++)
            {
                uint column = cx + cz * 64u;
                uint chunk = (cx >> 4) | ((cz >> 4) << 2);
                uint localColumn = (cx & 15u) | ((cz & 15u) << 4);
                uint scratchBase = metaWord(M_CHUNK_TABLE + chunk * 4u);
                uint count = scratchWord(scratchBase + 8u + localColumn * (1u + 2u * capacity));
                outSet(columnTable + column * 2u, pointsOffset + total * 2u);
                outSet(columnTable + column * 2u + 1u, (count & 0xFFFFu) | (genStep << 16) | (compression << 24));
                total += count;
            }
        }
        outSet(9u, total);
        outSet(17u, pointsOffset + total * 2u);
        return;
    }

    uint threadId = tid.x + tid.y * 16u;
    for (uint i = 0u; i < 16u; i++)
    {
        uint column = threadId + i * 256u;
        uint cx = column & 63u;
        uint cz = column >> 6;
        uint chunk = (cx >> 4) | ((cz >> 4) << 2);
        uint localColumn = (cx & 15u) | ((cz & 15u) << 4);
        uint chunkEntry = M_CHUNK_TABLE + chunk * 4u;
        uint scratchBase = metaWord(chunkEntry);
        uint blockRemapBase = metaWord(chunkEntry + 1u);
        uint biomeRemapBase = metaWord(chunkEntry + 2u);
        uint scratchColumn = scratchBase + 8u + localColumn * (1u + 2u * capacity);
        uint count = scratchWord(scratchColumn) & 0xFFFFu;
        uint start = outGet(columnTable + column * 2u);
        for (uint k = 0u; k < count; k++)
        {
            uint word0 = scratchWord(scratchColumn + 1u + k * 2u);
            uint word1 = scratchWord(scratchColumn + 2u + k * 2u);
            uint blockIndex = word0 & 0xFFFFu;
            uint biomeIndex = (word0 >> 16) & 0xFFFFu;
            uint sectionBlock = metaWord(blockRemapBase + blockIndex) & 0xFFFFu;
            uint sectionBiome = metaWord(biomeRemapBase + biomeIndex) & 0xFFFFu;
            uint outPos = start + k * 2u;
            outSet(outPos, sectionBlock | (sectionBiome << 16));
            outSet(outPos + 1u, word1);
        }
    }
}
