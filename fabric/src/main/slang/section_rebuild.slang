// Stage 4c: partial GLS1 section rebuild from existing GLS1 + changed chunk GCL1 outputs.
// Pass 0 (single thread): per-column source selection (changed chunk -> GCL1 scratch, else old
//   section), output column table + header counts/genStep/compression, EMPTY flag.
// Pass 1 (256 threads x 16 columns): copy points with palette remaps into the output point pool.

struct SectionRebuildPush
{
    uint2 oldBuf;      // existing GLS1 section (valid when M_HAS_OLD != 0)
    uint2 scratchBuf;  // changed chunk GCL1 outputs (per-chunk offsets in chunk table)
    uint2 outputBuf;   // output GLS1 (header/palettes/strings seeded by CPU)
    uint2 metaBuf;
    uint pass;
    uint pad0;
    uint pad1;
    uint pad2;
};
[[vk::push_constant]] SectionRebuildPush p;

static const uint COLUMN_COUNT = 4096u;
static const uint GCL1_HEADER_WORDS = 8u;

static const uint M_CHANGED_MASK = 0u;
static const uint M_HAS_OLD = 1u;
static const uint M_HEIGHT = 2u;
static const uint M_GEN_STEP = 3u;
static const uint M_COMPRESSION = 4u;
static const uint M_OLD_BLOCK_REMAP = 5u;
static const uint M_OLD_BIOME_REMAP = 6u;
static const uint M_CHUNK_TABLE = 8u;
static const uint M_OUTPUT_CAPACITY = 72u;

uint oldWord(uint index)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.oldBuf;
    return (*b)[index];
}
uint scratchWord(uint index)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.scratchBuf;
    return (*b)[index];
}
uint metaWord(uint index)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.metaBuf;
    return (*b)[index];
}
uint outGet(uint index)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.outputBuf;
    return (*b)[index];
}
void outSet(uint index, uint value)
{
    DescriptorHandle<RWStructuredBuffer<uint>> b = (DescriptorHandle<RWStructuredBuffer<uint>>)p.outputBuf;
    (*b)[index] = value;
}

int signedGen(uint v)
{
    v &= 0xFFu;
    return (v >= 128u) ? (int(v) - 256) : int(v);
}

groupshared uint gScanSum[256];
groupshared int gScanMinGen[256];
groupshared uint gScanMaxComp[256];

void columnInfo(uint col, uint changedMask, bool hasOld, uint capacity, uint oldTable, uint genStep, uint compression,
        out uint count, out uint gen, out uint comp)
{
    uint cx = col & 63u;
    uint cz = col >> 6;
    uint slot = (cx >> 4) | ((cz >> 4) << 2);
    bool changed = ((changedMask >> slot) & 1u) != 0u;
    count = 0u; gen = 0u; comp = 0u;
    if (changed)
    {
        uint chunkEntry = M_CHUNK_TABLE + slot * 4u;
        uint scratchBase = metaWord(chunkEntry);
        uint localColumn = (cx & 15u) | ((cz & 15u) << 4);
        uint colBase = scratchBase + GCL1_HEADER_WORDS + localColumn * (1u + 2u * capacity);
        count = scratchWord(colBase) & 0xFFFFu;
        gen = genStep;
        comp = compression;
    }
    else if (hasOld)
    {
        uint w1 = oldWord(oldTable + col * 2u + 1u);
        count = w1 & 0xFFFFu;
        gen = (w1 >> 16) & 0xFFu;
        comp = (w1 >> 24) & 0xFFu;
    }
}

void pass0(uint3 tid)
{
    uint t = tid.x + tid.y * 16u;
    uint changedMask = metaWord(M_CHANGED_MASK);
    bool hasOld = metaWord(M_HAS_OLD) != 0u;
    uint capacity = metaWord(M_HEIGHT) + 2u;
    uint oldTable = hasOld ? oldWord(15u) : 0u;
    uint genStep = metaWord(M_GEN_STEP) & 0xFFu;
    uint compression = metaWord(M_COMPRESSION) & 0xFFu;
    uint baseCol = t * 16u;
    uint sum = 0u;
    int lmin = 1000;
    uint lmax = 0u;
    for (uint k = 0u; k < 16u; k++)
    {
        uint count; uint gen; uint comp;
        columnInfo(baseCol + k, changedMask, hasOld, capacity, oldTable, genStep, compression, count, gen, comp);
        sum += count;
        int sg = signedGen(gen);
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
        for (uint i = 0u; i < 256u; i++)
        {
            uint s = gScanSum[i];
            gScanSum[i] = running;
            running += s;
            if (gScanMinGen[i] < mg) { mg = gScanMinGen[i]; }
            if (gScanMaxComp[i] > mc) { mc = gScanMaxComp[i]; }
        }
        uint outPoints = outGet(16u);
        uint newFlags = outGet(2u) & ~1u;
        outSet(2u, newFlags | (running == 0u ? 1u : 0u));
        outSet(9u, running);
        outSet(17u, outPoints + running * 2u);
        outSet(18u, uint(mg) & 0xFFu);
        outSet(19u, mc);
    }
    GroupMemoryBarrierWithGroupSync();
    uint running = gScanSum[t];
    uint outTable = outGet(15u);
    uint outPoints = outGet(16u);
    for (uint k = 0u; k < 16u; k++)
    {
        uint col = baseCol + k;
        uint count; uint gen; uint comp;
        columnInfo(col, changedMask, hasOld, capacity, oldTable, genStep, compression, count, gen, comp);
        outSet(outTable + col * 2u, outPoints + running * 2u);
        outSet(outTable + col * 2u + 1u, (count & 0xFFFFu) | (gen << 16) | (comp << 24));
        running += count;
    }
}

void pass1(uint3 tid)
{
    uint changedMask = metaWord(M_CHANGED_MASK);
    bool hasOld = metaWord(M_HAS_OLD) != 0u;
    uint capacity = metaWord(M_HEIGHT) + 2u;
    uint outTable = outGet(15u);
    uint oldTable = hasOld ? oldWord(15u) : 0u;
    uint oldBlockRemapBase = metaWord(M_OLD_BLOCK_REMAP);
    uint oldBiomeRemapBase = metaWord(M_OLD_BIOME_REMAP);
    if (tid.x >= 64u || tid.y >= 64u) { return; }
    {
        uint col = tid.x + tid.y * 64u;
        uint cx = col & 63u;
        uint cz = col >> 6;
        uint slot = (cx >> 4) | ((cz >> 4) << 2);
        bool changed = ((changedMask >> slot) & 1u) != 0u;
        uint outStart = outGet(outTable + col * 2u);
        if (changed)
        {
            uint chunkEntry = M_CHUNK_TABLE + slot * 4u;
            uint scratchBase = metaWord(chunkEntry);
            uint blockRemapBase = metaWord(chunkEntry + 1u);
            uint biomeRemapBase = metaWord(chunkEntry + 2u);
            uint localColumn = (cx & 15u) | ((cz & 15u) << 4);
            uint colBase = scratchBase + GCL1_HEADER_WORDS + localColumn * (1u + 2u * capacity);
            uint count = scratchWord(colBase) & 0xFFFFu;
            for (uint k = 0u; k < count; k++)
            {
                uint word0 = scratchWord(colBase + 1u + k * 2u);
                uint word1 = scratchWord(colBase + 2u + k * 2u);
                uint blockIdx = word0 & 0xFFFFu;
                uint biomeIdx = (word0 >> 16) & 0xFFFFu;
                uint block = metaWord(blockRemapBase + blockIdx) & 0xFFFFu;
                uint biome = metaWord(biomeRemapBase + biomeIdx) & 0xFFFFu;
                outSet(outStart + k * 2u, block | (biome << 16));
                outSet(outStart + k * 2u + 1u, word1);
            }
        }
        else if (hasOld)
        {
            uint w1 = oldWord(oldTable + col * 2u + 1u);
            uint count = w1 & 0xFFFFu;
            uint oldStart = oldWord(oldTable + col * 2u);
            for (uint k = 0u; k < count; k++)
            {
                uint word0 = oldWord(oldStart + k * 2u);
                uint word1 = oldWord(oldStart + k * 2u + 1u);
                uint blockIdx = word0 & 0xFFFFu;
                uint biomeIdx = (word0 >> 16) & 0xFFFFu;
                uint block = metaWord(oldBlockRemapBase + blockIdx) & 0xFFFFu;
                uint biome = metaWord(oldBiomeRemapBase + biomeIdx) & 0xFFFFu;
                outSet(outStart + k * 2u, block | (biome << 16));
                outSet(outStart + k * 2u + 1u, word1);
            }
        }
    }
}

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 tid : SV_DispatchThreadID)
{
    if (p.pass == 0u) { pass0(tid); }
    else { pass1(tid); }
}
