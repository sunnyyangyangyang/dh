// Stage 4b-3: GPU job packing. Converts one GRS1 render-column grid plus the precomputed
// set/model library into the same int[] job layout RawVkGpuMesher.tryHandle writes.
// Pass 0 (1 thread): build job set list (first appearance in palette order), set/model tables, header.
// Pass 1 (66x66 threads): copy columns/points and remap raw set ids to job set indices.

struct JobPackPush
{
    uint2 sectionBuf;   // GRS1 words
    uint2 libraryBuf;   // GpuMeshSetLibrary words
    uint2 paramBuf;
    uint2 outputBuf;    // job words
    uint2 scratchBuf;
    uint pass;
    uint pad;
};
[[vk::push_constant]] JobPackPush p;

static const uint GRID = 66u;
static const uint GRID_COLUMNS = GRID * GRID;
static const uint JOB_HEADER_WORDS = 32u;
static const uint SET_WORDS = 24u;
static const uint MODEL_WORDS = 12u;
static const uint COL_WORDS = 4u;
static const uint POINT_WORDS = 4u;

static const uint SET_OFFSET = 32u;

static const uint F_DRAW_MODELS = 4u;
static const uint F_USES_TEXTURES = 8u;

static const uint P_WORLD_MIN_Y = 0u;
static const uint P_JOB_FLAGS = 1u;
static const uint P_CAVE_CULL_MAX_Y = 2u;
static const uint P_SATURATION = 3u;
static const uint P_BRIGHTNESS = 4u;
static const uint P_DIRT_COLOR = 5u;
static const uint P_WATER_BLOCK_ID = 6u;
static const uint P_SHADE0 = 8u;

uint secGet(uint i)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.sectionBuf;
    return (*b)[i];
}
uint libGet(uint i)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.libraryBuf;
    return (*b)[i];
}
uint param(uint i)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.paramBuf;
    return (*b)[i];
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
uint outGet(uint i)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.outputBuf;
    return (*b)[i];
}
void outSet(uint i, uint v)
{
    DescriptorHandle<RWStructuredBuffer<uint>> b = (DescriptorHandle<RWStructuredBuffer<uint>>)p.outputBuf;
    (*b)[i] = v;
}

// scratch layout: [0]=jobSetCount, [1]=unused, [2..2+entryCount)=entryToJobSet, [2+entryCount..)=ordered entries

void considerEntry(uint entry, uint entryCount)
{
    uint entryBase = 2u;
    uint orderBase = 2u + entryCount;
    if (scratchGet(entryBase + entry) != 0xFFFFFFFFu) return;
    uint idx = scratchGet(0u);
    scratchSet(entryBase + entry, idx);
    scratchSet(orderBase + idx, entry);
    scratchSet(0u, idx + 1u);
}
void considerSetId(uint rawSetId, uint entryCount, uint setIdMapOffset)
{
    uint entry = libGet(setIdMapOffset + (rawSetId & 0xFFFFu));
    if (entry == 0xFFFFFFFFu || entry >= entryCount) return;
    considerEntry(entry, entryCount);
}
void scanColumnSets(uint colIdx, uint slices, uint pointsOffset, uint colTableOffset, uint entryCount, uint setIdMapOffset)
{
    uint cbase = colTableOffset + colIdx * COL_WORDS;
    uint colFlags = secGet(cbase + 2u);
    if ((colFlags & 1u) == 0u) return;
    for (uint i = 0u; i < slices; i++)
    {
        uint pbase = pointsOffset + (colIdx * slices + i) * POINT_WORDS;
        uint dataLo = secGet(pbase);
        uint dataHi = secGet(pbase + 1u);
        if ((dataLo == 0u && dataHi == 0u) || (dataLo >> 8) == 0u) break;
        uint attr = secGet(pbase + 3u);
        considerSetId(attr & 0xFFFFu, entryCount, setIdMapOffset);
    }
}

void runPass0()
{
    uint entryCount = libGet(0u);
    uint libSetOffset = libGet(1u);
    uint libModelOffset = libGet(2u);
    uint setIdMapOffset = libGet(4u);
    uint waterEntry = libGet(5u);
    uint jobFlags = param(P_JOB_FLAGS);
    bool drawModels = (jobFlags & F_DRAW_MODELS) != 0u;
    bool usesTextures = (jobFlags & F_USES_TEXTURES) != 0u;

    uint entryBase = 2u;
    for (uint i = 0u; i < entryCount; i++) scratchSet(entryBase + i, 0xFFFFFFFFu);
    scratchSet(0u, 0u);
    scratchSet(1u, 0u);

    uint slices = secGet(10u);
    uint colTableOffset = secGet(12u);
    uint pointsOffset = secGet(13u);

    // center 64x64 in palette creation order: x outer, z inner
    for (uint x = 0u; x < 64u; x++)
    {
        for (uint z = 0u; z < 64u; z++)
        {
            uint colIdx = (x + 1u) + (z + 1u) * GRID;
            scanColumnSets(colIdx, slices, pointsOffset, colTableOffset, entryCount, setIdMapOffset);
        }
    }
    // padded neighbor strips (present columns only), deterministic grid order
    for (uint gz = 0u; gz < GRID; gz++)
    {
        for (uint gx = 0u; gx < GRID; gx++)
        {
            bool isCenter = (gx >= 1u && gx <= 64u && gz >= 1u && gz <= 64u);
            if (isCenter) continue;
            scanColumnSets(gx + gz * GRID, slices, pointsOffset, colTableOffset, entryCount, setIdMapOffset);
        }
    }
    uint waterJobSet = 0xFFFFFFFFu;
    if (drawModels && waterEntry != 0xFFFFFFFFu && waterEntry < entryCount)
    {
        considerEntry(waterEntry, entryCount);
        waterJobSet = scratchGet(entryBase + waterEntry);
    }

    uint setCount = scratchGet(0u);
    uint orderBase = 2u + entryCount;
    uint modelCount = 0u;
    for (uint si = 0u; si < setCount; si++)
    {
        uint entry = scratchGet(orderBase + si);
        modelCount += libGet(libSetOffset + entry * SET_WORDS + 2u);
    }
    uint setOffset = JOB_HEADER_WORDS;
    uint modelOffset = setOffset + setCount * SET_WORDS;
    uint colOffset = modelOffset + modelCount * MODEL_WORDS;
    uint pointOffset = colOffset + GRID_COLUMNS * COL_WORDS;

    uint detail = secGet(3u);
    int sectionX = int(secGet(4u));
    int sectionZ = int(secGet(5u));
    uint blockWidth = 1u << detail;
    outSet(0u, uint(sectionX << (6 + int(detail))));
    outSet(1u, uint(sectionZ << (6 + int(detail))));
    outSet(2u, param(P_WORLD_MIN_Y));
    outSet(3u, detail);
    outSet(4u, blockWidth);
    outSet(5u, blockWidth * 64u);
    outSet(6u, slices);
    outSet(7u, jobFlags);
    outSet(8u, param(P_CAVE_CULL_MAX_Y));
    outSet(9u, param(P_SATURATION));
    outSet(10u, param(P_BRIGHTNESS));
    outSet(11u, param(P_DIRT_COLOR));
    outSet(12u, drawModels ? waterJobSet : 0xFFFFFFFFu);
    outSet(13u, param(P_WATER_BLOCK_ID));
    for (uint f = 0u; f < 6u; f++) outSet(14u + f, param(P_SHADE0 + f));
    outSet(20u, setCount);
    outSet(21u, modelCount);
    outSet(22u, setOffset);
    outSet(23u, modelOffset);
    outSet(24u, colOffset);
    outSet(25u, pointOffset);
    for (uint w = 26u; w < 32u; w++) outSet(w, 0u);

    uint modelCursor = 0u;
    for (uint si = 0u; si < setCount; si++)
    {
        uint entry = scratchGet(orderBase + si);
        uint metaBase = libSetOffset + entry * SET_WORDS;
        uint jobSetBase = setOffset + si * SET_WORDS;
        outSet(jobSetBase + 0u, libGet(metaBase + 0u));
        outSet(jobSetBase + 1u, modelCursor);
        uint qcount = libGet(metaBase + 2u);
        outSet(jobSetBase + 2u, qcount);
        for (uint w = 3u; w < 22u; w++) outSet(jobSetBase + w, libGet(metaBase + w));
        outSet(jobSetBase + 22u, 0u);
        outSet(jobSetBase + 23u, 0u);
        uint libModelBase = libModelOffset + libGet(metaBase + 1u) * MODEL_WORDS;
        uint jobModelBase = modelOffset + modelCursor * MODEL_WORDS;
        for (uint q = 0u; q < qcount; q++)
        {
            for (uint w = 0u; w < MODEL_WORDS; w++)
            {
                uint v = libGet(libModelBase + q * MODEL_WORDS + w);
                if (w == 7u)
                {
                    v = (v & 0xFFFFu) | (usesTextures ? (v & 0xFFFF0000u) : 0u);
                }
                outSet(jobModelBase + q * MODEL_WORDS + w, v);
            }
        }
        modelCursor += qcount;
    }
}

void runPass1(uint gx, uint gz)
{
    uint slices = secGet(10u);
    uint colTableOffset = secGet(12u);
    uint pointsOffset = secGet(13u);
    uint entryCount = libGet(0u);
    uint setIdMapOffset = libGet(4u);
    uint jobFlags = param(P_JOB_FLAGS);
    uint colOffset = outGet(24u);
    uint pointOffset = outGet(25u);
    uint colIdx = gx + gz * GRID;
    uint grsBase = colTableOffset + colIdx * COL_WORDS;
    uint colFlags = secGet(grsBase + 2u);
    if ((colFlags & 1u) == 0u) return;
    uint jobColBase = colOffset + colIdx * COL_WORDS;
    outSet(jobColBase + 0u, secGet(grsBase + 0u));
    outSet(jobColBase + 1u, secGet(grsBase + 1u));
    bool modelsEnabled = ((colFlags & 2u) != 0u) && ((jobFlags & F_DRAW_MODELS) != 0u);
    outSet(jobColBase + 2u, 1u | (modelsEnabled ? 2u : 0u));
    outSet(jobColBase + 3u, 0u);
    for (uint i = 0u; i < slices; i++)
    {
        uint grsP = pointsOffset + (colIdx * slices + i) * POINT_WORDS;
        uint jobP = pointOffset + (colIdx * slices + i) * POINT_WORDS;
        uint dataLo = secGet(grsP);
        uint dataHi = secGet(grsP + 1u);
        uint blockId = secGet(grsP + 2u);
        uint attr = secGet(grsP + 3u);
        uint rawSetId = attr & 0xFFFFu;
        uint jobSet = 0xFFFFu;
        uint entry = libGet(setIdMapOffset + rawSetId);
        if (entry != 0xFFFFFFFFu && entry < entryCount)
        {
            uint mapped = scratchGet(2u + entry);
            if (mapped != 0xFFFFFFFFu) jobSet = mapped & 0xFFFFu;
        }
        uint fluid = (attr >> 16) & 0xFu;
        uint waterlogged = attr & (1u << 20);
        outSet(jobP + 0u, dataLo);
        outSet(jobP + 1u, dataHi);
        outSet(jobP + 2u, blockId);
        outSet(jobP + 3u, (jobSet & 0xFFFFu) | (fluid << 16) | waterlogged);
    }
}

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 tid : SV_DispatchThreadID)
{
    if (p.pass == 0u)
    {
        if (tid.x == 0u && tid.y == 0u) { runPass0(); }
        return;
    }
    if (tid.x >= GRID || tid.y >= GRID) { return; }
    runPass1(tid.x, tid.y);
}
