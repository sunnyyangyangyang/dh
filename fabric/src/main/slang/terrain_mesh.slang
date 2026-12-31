// Stage 4b: GPU meshing. One thread per interior column of a render section; ports
// ColumnRenderBufferBuilder + ColumnBox + ColumnModel + FluidSurfaceUtil into compute.
// Emits DH quad records (32 bytes each) directly into the GPU record arena.
// Push data block (vkCmdPushDataEXT); handles are descriptor-heap indices (see TerrainRoot).

struct MeshPush
{
    uint jobCount;
    uint jobTableWord;
    uint pad0;
    uint pad1;
    uint2 arenaSlabs;
    uint2 meshCounts;
    uint2 meshInput;
};
[[vk::push_constant]] MeshPush mpPush;

// Per-invocation job parameters, filled in meshMain from the frame's batch job table.
struct MeshParams
{
    uint baseWord;  // word offset of this job's header in the mesh input buffer
    uint slot;      // record arena slot id
    uint2 arenaSlabs;
    uint2 meshCounts;
    uint2 meshInput;
};
static MeshParams mp;

static const int PASS_OPAQUE = 0;
static const int PASS_NOSSAO = 1;
static const int PASS_TRANSPARENT = 2;
static const int PAGE_RECORDS = 2048;
static const int PAGE_SHIFT = 11;
static const int OPAQUE_PAGES = 32;
static const int NOSSAO_PAGES = 40;
static const int TRANSPARENT_PAGES = 8;
static const int SLOT_PAGES = 80;
static const int CAP_OPAQUE = 65536;
static const int CAP_NOSSAO = 81920;
static const int CAP_TRANSPARENT = 16384;
static const int SLAB_RECORDS = 1048576; // keep in sync with dh_gpu_types.slangh
static const int SLOT_COUNTER_WORDS = 16;
static const int SLOT_MIN_Y_WORD = 6;
static const int SLOT_MAX_Y_WORD = 9;
// MAX_SLOTS = 8192 (keep in sync with RawVkGpuMesher and dh_gpu_types.slangh)
static const uint CONTROL_BASE_WORD = 131072u;
static const uint LOST_WORD = 131072u;
static const uint PAGE_TABLE_BASE_WORD = 131080u;
static const int GRID = 66;
static const int SET_WORDS = 24;
static const int MODEL_WORDS = 12;
static const int COL_WORDS = 4;
static const int POINT_WORDS = 4;

static const int H_MIN_X = 0;
static const int H_MIN_Z = 1;
static const int H_WORLD_MIN_Y = 2;
static const int H_DATA_DETAIL = 3;
static const int H_BLOCK_WIDTH = 4;
static const int H_SECTION_WIDTH = 5;
static const int H_VERTICAL_SLICES = 6;
static const int H_FLAGS = 7;
static const int H_CAVE_CULL_MAX_Y = 8;
static const int H_SATURATION = 9;
static const int H_BRIGHTNESS = 10;
static const int H_DIRT_COLOR = 11;
static const int H_WATER_SET = 12;
static const int H_WATER_BLOCK_ID = 13;
static const int H_SHADE0 = 14;
static const int H_SET_COUNT = 20;
static const int H_MODEL_COUNT = 21;
static const int H_SET_OFFSET = 22;
static const int H_MODEL_OFFSET = 23;
static const int H_COL_OFFSET = 24;
static const int H_POINT_OFFSET = 25;

static const int F_DO_TRANSPARENCY = 1;
static const int F_LOWER_FLUID = 2;
static const int F_DRAW_MODELS = 4;
static const int F_USES_TEXTURES = 8;
static const int F_CAVE_CULLING = 16;
static const int F_GRASS_MODE_SHIFT = 5;

static const int2 DH_DIRECTION_CORNERS[24] =
{
    int2(1, 0), int2(1, 1), int2(0, 1), int2(0, 0), // down
    int2(0, 0), int2(0, 1), int2(1, 1), int2(1, 0), // up
    int2(0, 0), int2(0, 1), int2(1, 1), int2(1, 0), // north
    int2(1, 0), int2(1, 1), int2(0, 1), int2(0, 0), // south
    int2(0, 0), int2(1, 0), int2(1, 1), int2(0, 1), // west
    int2(0, 1), int2(1, 1), int2(1, 0), int2(0, 0)  // east
};

// ---------------- header / tables ----------------
uint meshInputWord(uint idx)
{
    DescriptorHandle<StructuredBuffer<uint>> buf = (DescriptorHandle<StructuredBuffer<uint>>)mp.meshInput;
    return (*buf)[idx];
}
uint hdrU(int i) { return meshInputWord(mp.baseWord + uint(i)); }
int hdrI(int i) { return int(hdrU(i)); }
float hdrF(int i) { return asfloat(hdrU(i)); }
bool flagOn(int bitMask) { return (hdrU(H_FLAGS) & uint(bitMask)) != 0; }
int verticalSlices() { return hdrI(H_VERTICAL_SLICES); }
int grassMode() { return (hdrI(H_FLAGS) >> F_GRASS_MODE_SHIFT) & 7; }
float saturation() { return hdrF(H_SATURATION); }
float brightness() { return hdrF(H_BRIGHTNESS); }
float shadeOf(int dir) { return hdrF(H_SHADE0 + dir); }
// table/column/point offsets are relative to the job start, so they need baseWord too
int setBase() { return int(mp.baseWord) + hdrI(H_SET_OFFSET); }
int modelBase() { return int(mp.baseWord) + hdrI(H_MODEL_OFFSET); }
int colBase() { return int(mp.baseWord) + hdrI(H_COL_OFFSET); }
int pointBase() { return int(mp.baseWord) + hdrI(H_POINT_OFFSET); }

uint colIndex(int rx, int rz) { return uint((rx + 1) + (rz + 1) * GRID); }
uint colWord(int rx, int rz, int w) { return meshInputWord(uint(colBase()) + colIndex(rx, rz) * uint(COL_WORDS) + uint(w)); }
bool colPresent(int rx, int rz)
{
    if (rx < -1 || rx > 64 || rz < -1 || rz > 64) { return false; }
    return (colWord(rx, rz, 2) & 1u) != 0u;
}
bool colModels(int rx, int rz)
{
    if (rx < -1 || rx > 64 || rz < -1 || rz > 64) { return false; }
    return (colWord(rx, rz, 2) & 2u) != 0u;
}
struct DPoint
{
    uint lo;
    uint hi;
};
DPoint zeroPoint() { DPoint d; d.lo = 0u; d.hi = 0u; return d; }
DPoint makePoint(uint lo, uint hi) { DPoint d; d.lo = lo; d.hi = hi; return d; }
DPoint colVoid(int rx, int rz)
{
    return makePoint(colWord(rx, rz, 0), colWord(rx, rz, 1));
}
uint pointWordOffset(int rx, int rz, int slice)
{
    return uint(pointBase()) + (colIndex(rx, rz) * uint(verticalSlices()) + uint(slice)) * uint(POINT_WORDS);
}
DPoint pointData(int rx, int rz, int slice)
{
    uint p = pointWordOffset(rx, rz, slice);
    return makePoint(meshInputWord(p), meshInputWord(p + 1u));
}
int pointBlockId(int rx, int rz, int slice) { return int(meshInputWord(pointWordOffset(rx, rz, slice) + 2u)); }
int pointSetIndex(int rx, int rz, int slice) { return int(meshInputWord(pointWordOffset(rx, rz, slice) + 3u) & 0xFFFFu); }
int pointFluid(int rx, int rz, int slice) { return int((meshInputWord(pointWordOffset(rx, rz, slice) + 3u) >> 16u) & 0xFu); }
bool pointWaterlogged(int rx, int rz, int slice) { return (meshInputWord(pointWordOffset(rx, rz, slice) + 3u) & (1u << 20u)) != 0u; }

uint setWord(int si, int w) { return meshInputWord(uint(setBase()) + uint(si) * uint(SET_WORDS) + uint(w)); }
int setFlags(int si) { return int(setWord(si, 0)); }
bool setWaterlogged(int si) { return (setFlags(si) & 1) != 0; }
bool setFlatNearSide(int si) { return (setFlags(si) & 2) != 0; }
bool setFaceFull(int si, int face) { return (setFlags(si) & (1 << (3 + face))) != 0; }
int setTileCount(int si) { return (setFlags(si) >> 9) & 0x1F; }
int setFaceTile(int si, int idx)
{
    if (si < 0 || idx < 0 || idx >= setTileCount(si)) { return 0; }
    uint w = setWord(si, 11 + idx / 2);
    return ((idx & 1) == 0) ? int(w & 0xFFFFu) : int(w >> 16u);
}
int setFaceColor(int si, int face) { return int(setWord(si, 5 + face)); }
int setModelStart(int si) { return int(setWord(si, 1)); }
int setModelCount(int si) { return int(setWord(si, 2)); }
float setMaxH(int si) { return asfloat(setWord(si, 3)); }
float setMaxV(int si) { return asfloat(setWord(si, 4)); }
int setSidePieceCode(int si, int face) { return int(setWord(si, 16 + face)); }

uint mqWord(int mi, int w) { return meshInputWord(uint(modelBase()) + uint(mi) * uint(MODEL_WORDS) + uint(w)); }
int3 mqCorner(int mi, int corner)
{
    uint v = mqWord(mi, corner);
    return int3(int(v & 511u), int((v >> 9u) & 511u), int((v >> 18u) & 511u));
}
int2 mqUv(int mi, int corner)
{
    uint w = mqWord(mi, 4 + corner / 2);
    int shift = (corner & 1) * 16;
    return int2(int((w >> shift) & 255u), int((w >> (shift + 8)) & 255u));
}
int mqCullDir(int mi) { return int(mqWord(mi, 6) & 7u); }
int mqShadeDir(int mi) { return int((mqWord(mi, 6) >> 3u) & 7u); }
bool mqAO(int mi) { return (mqWord(mi, 6) & (1u << 6u)) != 0u; }
int mqTile(int mi) { return int(mqWord(mi, 7) >> 16u); }
int mqColor(int mi) { return int(mqWord(mi, 8)); }
int mqTableIndex(int mi) { return int(mqWord(mi, 9)); }

// ---------------- data point helpers ----------------
bool doesExist(DPoint d) { return d.lo != 0u || d.hi != 0u; }
bool hasZeroHeight(DPoint d) { return ((d.lo >> 8) & 0xFFFFFFu) == 0u; }
int getYMax(DPoint d) { return int((d.lo >> 20) & 0xFFFu); }
int getYMin(DPoint d) { return int((d.lo >> 8) & 0xFFFu); }
int getLightSky(DPoint d) { return int(d.lo & 0xFu); }
int getLightBlock(DPoint d) { return int((d.lo >> 4) & 0xFu); }
int getMaterial(DPoint d) { return int((d.hi >> 28) & 0xFu); }
int getAlpha(DPoint d) { return (int((d.hi >> 24) & 0xFu) << 4) | 0xF; }
int getColor(DPoint d) { return int(d.hi & 0xFFFFFFu) | (getAlpha(d) << 24); }
bool isFluidData(DPoint d) { int m = getMaterial(d); return m == 12 || m == 6; }
bool isSameFluidOnTop(DPoint data, DPoint above)
{
    return doesExist(above) && getYMin(above) == getYMax(data) && getMaterial(above) == getMaterial(data);
}
bool isSurfaceLowered(DPoint data, DPoint above) { return isFluidData(data) && !isSameFluidOnTop(data, above); }

// ---------------- color helpers ----------------
int colorAlpha(int c) { return (c >> 24) & 0xFF; }
int colorRed(int c) { return (c >> 16) & 0xFF; }
int colorGreen(int c) { return (c >> 8) & 0xFF; }
int colorBlue(int c) { return c & 0xFF; }
int colorSetAlpha(int c, int a) { return (a << 24) | (c & 0xFFFFFF); }
int argbInt(int a, int r, int g, int b) { return (a << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF); }
int argbFloat(float a, float r, float g, float b)
{
    return (int(a * 255.0f) << 24) | (int(r * 255.0f) << 16) | (int(g * 255.0f) << 8) | int(b * 255.0f);
}
int applyShade(int c, float shade)
{
    int a = colorAlpha(c);
    int r = colorRed(c); int g = colorGreen(c); int b = colorBlue(c);
    if (shade < 1.0f)
    {
        r = int(max(float(r) * shade, 0.0f));
        g = int(max(float(g) * shade, 0.0f));
        b = int(max(float(b) * shade, 0.0f));
    }
    else
    {
        r = int(min(float(r) * shade, 255.0f));
        g = int(min(float(g) * shade, 255.0f));
        b = int(min(float(b) * shade, 255.0f));
    }
    return argbInt(a, r, g, b);
}
int ahsvToArgb(float a, float h, float s, float v)
{
    if (a > 1.0f) { a = 1.0f; }
    if (h > 360.0f) { h -= 360.0f; }
    if (s > 1.0f) { s = 1.0f; }
    if (v > 1.0f) { v = 1.0f; }
    if (s == 0.0f) { return argbFloat(a, v, v, v); }
    h /= 60.0f;
    int i = int(floor(h));
    float f = h - float(i);
    float p = v * (1.0f - s);
    float q = v * (1.0f - s * f);
    float t = v * (1.0f - s * (1.0f - f));
    if (i == 0) { return argbFloat(a, v, t, p); }
    if (i == 1) { return argbFloat(a, q, v, p); }
    if (i == 2) { return argbFloat(a, p, v, t); }
    if (i == 3) { return argbFloat(a, p, q, v); }
    if (i == 4) { return argbFloat(a, t, p, v); }
    return argbFloat(a, v, p, q);
}
int applyColorSettings(int c, float sat, float bright)
{
    if (sat == 1.0f && bright == 1.0f) { return c; }
    float a = float(colorAlpha(c)) / 255.0f;
    float r = float(colorRed(c)) / 255.0f;
    float g = float(colorGreen(c)) / 255.0f;
    float b = float(colorBlue(c)) / 255.0f;
    float mn = min(min(r, g), b);
    float mx = max(max(r, g), b);
    float v = mx;
    float delta = mx - mn;
    float s = 0.0f;
    float h = 0.0f;
    if (mx != 0.0f)
    {
        s = delta / mx;
        if (delta != 0.0f)
        {
            if (r == mx) { h = (g - b) / delta; }
            else if (g == mx) { h = 2.0f + (b - r) / delta; }
            else { h = 4.0f + (r - g) / delta; }
            h *= 60.0f;
            if (h < 0.0f) { h += 360.0f; }
        }
    }
    return ahsvToArgb(a, h, s * sat, v * bright);
}
int toRgbaWord(int c)
{
    int a = flagOn(F_DO_TRANSPARENCY) ? colorAlpha(c) : 255;
    return colorRed(c) | (colorGreen(c) << 8) | (colorBlue(c) << 16) | (a << 24);
}
int packLight(int sky, int block) { return (sky & 15) | ((block & 15) << 4); }

// ---------------- record emission ----------------
// Per-thread local-Y bounds accumulators for each pass (0 opaque, 1 noSSAO, 2 transparent).
static int gPassMinY[3];
static int gPassMaxY[3];
groupshared int gGroupMinY[3 * 64];
groupshared int gGroupMaxY[3 * 64];

void emitRecord(int pass, uint4 firstWords, uint4 lastWords)
{
    DescriptorHandle<RWStructuredBuffer<uint>> counts = (DescriptorHandle<RWStructuredBuffer<uint>>)mp.meshCounts;
    uint slotBase = mp.slot * uint(SLOT_COUNTER_WORDS);
    uint idx = 0;
    InterlockedAdd((*counts)[slotBase + uint(pass)], 1u, idx);
    int cap; int pageOffset;
    if (pass == PASS_OPAQUE) { cap = CAP_OPAQUE; pageOffset = 0; }
    else if (pass == PASS_NOSSAO) { cap = CAP_NOSSAO; pageOffset = OPAQUE_PAGES; }
    else { cap = CAP_TRANSPARENT; pageOffset = OPAQUE_PAGES + NOSSAO_PAGES; }
    if (idx >= uint(cap))
    {
        InterlockedAdd((*counts)[LOST_WORD], 1u);
        return;
    }
    // Pages are assigned by the CPU in the page table (host-visible counts buffer):
    // slot -> pass -> page ordinal. Each page holds PAGE_RECORDS contiguous records.
    uint pageOrd = idx >> uint(PAGE_SHIFT);
    uint pageWord = PAGE_TABLE_BASE_WORD + mp.slot * uint(SLOT_PAGES) + uint(pageOffset) + pageOrd;
    uint pageId = (*counts)[pageWord];
    if (pageId == 0xFFFFFFFFu)
    {
        InterlockedAdd((*counts)[LOST_WORD], 1u);
        return;
    }
    uint rec = pageId * uint(PAGE_RECORDS) + (idx & uint(PAGE_RECORDS - 1));
    uint slab = rec / uint(SLAB_RECORDS);
    uint inSlab = rec % uint(SLAB_RECORDS);
    DescriptorHandle<StructuredBuffer<uint>> slabTable =
        (DescriptorHandle<StructuredBuffer<uint>>)mp.arenaSlabs;
    uint slabHandle = (*slabTable)[slab];
    DescriptorHandle<RWStructuredBuffer<uint4>> arena =
        (DescriptorHandle<RWStructuredBuffer<uint4>>)uint2(slabHandle, 0u);
    (*arena)[inSlab * 2u] = firstWords;
    (*arena)[inSlab * 2u + 1u] = lastWords;
}
int getCornerDrop(int topDrops, bool isMaxX, bool isMaxZ)
{
    int shift = isMaxZ ? (isMaxX ? 12 : 8) : (isMaxX ? 4 : 0);
    return (topDrops >> shift) & 0xF;
}
void emitBoxQuad(int dir, int x, int y, int z, int widthEW, int widthNSH, int color, int tileId,
        int material, int blockId, int skyLight, int blockLight, int topDrops, bool usesModelUv)
{
    int pass = (flagOn(F_DO_TRANSPARENCY) && colorAlpha(color) < 255) ? PASS_TRANSPARENT : PASS_OPAQUE;
    int topColor = color;
    int bottomColor = color;
    int gm = grassMode();
    if (material == 13 && gm != 0 && (dir >= 2 || dir == 0))
    {
        float sh = shadeOf(dir);
        for (int i = 0; i < 4; i++)
        {
            int2 cb = DH_DIRECTION_CORNERS[dir * 4 + i];
            bool toDirt = (gm == 2) || ((gm == 1 || gm == 3) && cb.y == 0) || (dir == 0);
            if (toDirt)
            {
                int c = applyShade(hdrI(H_DIRT_COLOR), sh);
                if (cb.y == 0) { bottomColor = c; } else { topColor = c; }
            }
        }
    }
    int cornerDrops = 0;
    if (topDrops != 0)
    {
        for (int i = 0; i < 4; i++)
        {
            int2 cb = DH_DIRECTION_CORNERS[dir * 4 + i];
            int dx = 0; int dy = 0; int dz = 0;
            if (dir >= 4) { dy = (cb.y == 1) ? widthNSH : 0; dz = (cb.x == 1) ? widthEW : 0; }
            else if (dir <= 1) { dx = (cb.x == 1) ? widthEW : 0; dz = (cb.y == 1) ? widthNSH : 0; }
            else { dx = (cb.x == 1) ? widthEW : 0; dy = (cb.y == 1) ? widthNSH : 0; }
            if (dir == 1 || dy > 0)
            {
                bool isMaxX = (dir == 5) || (dx > 0);
                bool isMaxZ = (dir == 3) || (dz > 0);
                int drop = getCornerDrop(topDrops, isMaxX, isMaxZ);
                cornerDrops |= (drop * 16) << (i * 8);
            }
        }
    }
    int w0 = (x & 0xFFFF) | (y << 16);
    int w1 = (z & 0xFFFF) | (tileId << 16);
    int w2 = (widthEW & 0xFFFF) | (widthNSH << 16);
    int w3 = toRgbaWord(topColor);
    int w4 = toRgbaWord(bottomColor);
    int w6 = (blockId & 0xFFFFFF) | (material << 24);
    int dirFlags = dir | (usesModelUv ? 16 : 0);
    int w7 = packLight(skyLight, blockLight) | (dirFlags << 8);
    int quadMinY = y;
    int quadMaxY = y;
    if (dir >= 2)
    {
        quadMaxY = y + widthNSH;
    }
    else if (dir == 1 && topDrops != 0)
    {
        quadMinY = y - 1;
    }
    gPassMinY[pass] = min(gPassMinY[pass], quadMinY);
    gPassMaxY[pass] = max(gPassMaxY[pass], quadMaxY);
    emitRecord(pass, uint4(w0, w1, w2, w3), uint4(w4, cornerDrops, w6, w7));
}
void emitModelRecord(int pass, int x, int y, int z, int color, int tileId, int material, int blockId,
        int skyLight, int blockLight, int direction, int topDrops, int offX, int offY, int offZ,
        int modelTableIndex, bool isFlatNearSide)
{
    // Conservative model bounds: 256th-block corners + signed 10-bit plant offsets + water lowering.
    gPassMinY[pass] = min(gPassMinY[pass], y - 2);
    gPassMaxY[pass] = max(gPassMaxY[pass], y + 3);
    int cornerDrops = 0;
    if (topDrops != 0)
    {
        cornerDrops = ((getCornerDrop(topDrops, false, false) * 16) & 0xFF)
                | (((getCornerDrop(topDrops, true, false) * 16) & 0xFF) << 8)
                | (((getCornerDrop(topDrops, false, true) * 16) & 0xFF) << 16)
                | (((getCornerDrop(topDrops, true, true) * 16) & 0xFF) << 24);
    }
    int w0 = (x & 0xFFFF) | (y << 16);
    int w1 = (z & 0xFFFF) | (tileId << 16);
    int w2 = modelTableIndex;
    int w3 = toRgbaWord(color);
    int w4 = (offX & 0x3FF) | ((offY & 0x3FF) << 10) | ((offZ & 0x3FF) << 20);
    int w6 = (blockId & 0xFFFFFF) | (material << 24);
    int dirFlags = direction | 8 | (isFlatNearSide ? 32 : 0);
    int w7 = packLight(skyLight, blockLight) | (dirFlags << 8);
    emitRecord(pass, uint4(w0, w1, w2, w3), uint4(w4, cornerDrops, w6, w7));
}

// ---------------- set / model hide helpers ----------------
int oppositeFace(int f) { return f ^ 1; }
int3 faceNormal(int f)
{
    if (f == 0) { return int3(0, -1, 0); }
    if (f == 1) { return int3(0, 1, 0); }
    if (f == 2) { return int3(0, 0, -1); }
    if (f == 3) { return int3(0, 0, 1); }
    if (f == 4) { return int3(-1, 0, 0); }
    return int3(1, 0, 0);
}
int3 crossI(int3 a, int3 b)
{
    return int3(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x);
}
int dotI(int3 a, int3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
int64_t dot64I(int3 a, int3 b)
{
    return int64_t(a.x) * int64_t(b.x) + int64_t(a.y) * int64_t(b.y) + int64_t(a.z) * int64_t(b.z);
}
bool pointOnQuad(int ni, int3 point)
{
    int3 c0 = mqCorner(ni, 0); int3 c1 = mqCorner(ni, 1);
    int3 c2 = mqCorner(ni, 2); int3 c3 = mqCorner(ni, 3);
    int3 facing = crossI(c2 - c0, c3 - c1);
    // dot(cross, facing) can reach ~1.2e12, so the edge tests need 64-bit products.
    if (facing.x == 0 && facing.y == 0 && facing.z == 0) { return false; }
    for (int e = 0; e < 4; e++)
    {
        int3 from = (e == 0) ? c0 : ((e == 1) ? c1 : ((e == 2) ? c2 : c3));
        int3 to = (e == 0) ? c1 : ((e == 1) ? c2 : ((e == 2) ? c3 : c0));
        int3 edge = to - from;
        int3 toPoint = point - from;
        int3 edgeCross = crossI(edge, toPoint);
        if (dot64I(toPoint, facing) != 0 || dot64I(edgeCross, facing) < 0) { return false; }
    }
    return true;
}
bool quadInsideNeighbor(int mi, int ni, int side)
{
    int3 n = faceNormal(side);
    for (int c = 0; c < 4; c++)
    {
        int3 corner = mqCorner(mi, c);
        int3 moved = corner - n * 256;
        if (!pointOnQuad(ni, moved)) { return false; }
    }
    return true;
}
bool sideHiddenBy(int modelSet, int neighborSet, int side)
{
    if (modelSet < 0 || neighborSet < 0) { return false; }
    int thisStart = setModelStart(modelSet);
    int thisCount = setModelCount(modelSet);
    int nStart = setModelStart(neighborSet);
    int nCount = setModelCount(neighborSet);
    int opp = oppositeFace(side);
    bool anyShape = false;
    for (int q = 0; q < thisCount; q++)
    {
        int mi = thisStart + q;
        if (mqCullDir(mi) != side) { continue; }
        anyShape = true;
        bool hidden = false;
        for (int n = 0; n < nCount; n++)
        {
            int ni = nStart + n;
            if (mqCullDir(ni) != opp) { continue; }
            if ((mqWord(ni, 6) & (1u << 8u)) != 0u) { continue; }
            if (quadInsideNeighbor(mi, ni, side)) { hidden = true; break; }
        }
        if (!hidden) { return false; }
    }
    return anyShape;
}
bool hasFullFace(int setIdx, int side)
{
    return setIdx < 0 || setModelCount(setIdx) == 0 || setFaceFull(setIdx, side) || setWaterlogged(setIdx);
}
bool neighborHidesSide(DPoint neighbor, int neighborSet, int modelSet, int side)
{
    if (!doesExist(neighbor)) { return false; }
    if (flagOn(F_DO_TRANSPARENCY) && getAlpha(neighbor) < 255) { return false; }
    return hasFullFace(neighborSet, oppositeFace(side)) || sideHiddenBy(modelSet, neighborSet, side);
}
int getSkyLightInFluid(int topSkyLight, int fluidMaxY, int blockY)
{
    int blocksBelowTop = fluidMaxY - 1 - blockY;
    return max(topSkyLight - blocksBelowTop, 0);
}

// ---------------- side face construction ----------------
struct SegCtx
{
    int dir; int x; int z; int width;
    int color; int tileId; int material; int blockId; int blockLight;
    int yMin; int yMax; int topDrops; int wmsIdx;
    bool inputTransparent;
    int grassSideTileId; int grassOverlayTileId; int grassOverlayColor; int grassSideColor;
    bool hasGrassOverlay;
};

void emitSegCtx(int dir, int x, int y, int z, int width, int height, int color, int tileId, int material,
        int blockId, int skyLight, int blockLight, int topDrops, int wmsIdx, bool usesModelUv);
void emitAdjQuad(int dir, int x, int y, int z, int width, int height, int color, int tileId, int material,
        int blockId, int skyLight, int blockLight, int topDrops, int wmsIdx, bool usesModelUv);

void emitVerticalFromSegments(SegCtx ctx, int startY, int endY, int skyLight, bool covered)
{
    if (skyLight < 0) { return; }
    if (ctx.inputTransparent && covered) { return; }
    int quadTopY = endY;
    int bottomY = startY;
    if (ctx.grassSideTileId != 0 && quadTopY == ctx.yMax)
    {
        emitSegCtx(ctx.dir, ctx.x, ctx.yMax - 1, ctx.z, ctx.width, 1, ctx.grassSideColor, ctx.grassSideTileId,
                ctx.material, ctx.blockId, skyLight, ctx.blockLight, 0, ctx.wmsIdx, ctx.hasGrassOverlay);
        if (ctx.hasGrassOverlay)
        {
            emitSegCtx(ctx.dir, ctx.x, ctx.yMax - 1, ctx.z, ctx.width, 1, ctx.grassOverlayColor, ctx.grassOverlayTileId,
                    ctx.material, ctx.blockId, skyLight, ctx.blockLight, 0, ctx.wmsIdx, true);
        }
        quadTopY--;
    }
    int height = quadTopY - bottomY;
    if (height <= 0) { return; }
    int td = (endY == ctx.yMax) ? ctx.topDrops : 0;
    emitSegCtx(ctx.dir, ctx.x, bottomY, ctx.z, ctx.width, height, ctx.color, ctx.tileId,
            ctx.material, ctx.blockId, skyLight, ctx.blockLight, td, ctx.wmsIdx, false);
}
int addRangeSegmentsEmit(SegCtx ctx, int unsplitTopY, int rangeStart, int rangeEnd, int newLight, bool coversRange)
{
    if (unsplitTopY <= rangeStart || ctx.yMin >= rangeEnd) { return unsplitTopY; }
    if (unsplitTopY > rangeEnd)
    {
        emitVerticalFromSegments(ctx, rangeEnd, unsplitTopY, 15, false);
    }
    int overlapStart = max(ctx.yMin, rangeStart);
    int overlapEnd = min(unsplitTopY, rangeEnd);
    int minLight = min(newLight, 15);
    emitVerticalFromSegments(ctx, overlapStart, overlapEnd, minLight, coversRange);
    return overlapStart;
}
bool isSameTransparentBlock(DPoint adjData, int dataPointColor, int materialId)
{
    return getMaterial(adjData) == materialId && (materialId == 12 || getColor(adjData) == dataPointColor);
}
int addAdjPointSegmentsEmit(SegCtx ctx, int unsplitTopY, DPoint adjPoint, DPoint adjAbove, DPoint adjBelow,
        int adjSet, bool onBorder, int caveCullingMaxY, bool transparencyEnabled, bool inputTransparent,
        int dataPointColor, int irisMaterialId)
{
    int adjMinY = getYMin(adjPoint);
    int adjMaxY = getYMax(adjPoint);
    bool adjOverVoid = !doesExist(adjBelow);
    bool adjTransparent = !adjOverVoid && getAlpha(adjPoint) < 255 && transparencyEnabled;
    bool adjSeeThrough = adjTransparent || !hasFullFace(adjSet, oppositeFace(ctx.dir));
    int adjSkyLight = getLightSky(adjPoint);
    bool adjCoversRange = true;
    bool isSameFluid = isFluidData(adjPoint) && getMaterial(adjPoint) == irisMaterialId;
    if (!adjTransparent && !isSameFluid && isSurfaceLowered(adjPoint, adjAbove)) { adjMaxY--; }
    int lightToApply;
    if (!adjSeeThrough)
    {
        bool isLit = getLightSky(adjPoint) != 0 || getLightBlock(adjPoint) != 0;
        bool useAdjLighting = onBorder && isLit && getYMax(adjPoint) >= caveCullingMaxY && !isSameFluid;
        lightToApply = useAdjLighting ? adjSkyLight : -1;
    }
    else if (inputTransparent && isSameTransparentBlock(adjPoint, dataPointColor, irisMaterialId))
    {
        lightToApply = -1;
    }
    else
    {
        lightToApply = adjTransparent ? getLightSky(adjBelow) : adjSkyLight;
        adjCoversRange = false;
    }
    int adjAboveMinY = getYMin(adjAbove);
    if (adjMaxY < adjAboveMinY)
    {
        unsplitTopY = addRangeSegmentsEmit(ctx, unsplitTopY, adjMaxY, adjAboveMinY, adjSkyLight, false);
    }
    return addRangeSegmentsEmit(ctx, unsplitTopY, adjMinY, adjMaxY, lightToApply, adjCoversRange);
}
int firstIndexBelowY(int rx, int rz, int y)
{
    int low = 0;
    int high = verticalSlices();
    while (low < high)
    {
        int middle = (low + high) >> 1;
        if (getYMin(pointData(rx, rz, middle)) >= y) { low = middle + 1; }
        else { high = middle; }
    }
    return low;
}

void buildSideFace(int dir, int x, int yMin, int z, int width, int ySize, int colorIn, int faceSet,
        int material, int blockId, int blockLight, int topDrops, int wmsIdx, int rx, int rz,
        int caveCullingMaxY, bool transparencyEnabled, int dataPointColor)
{
    float shade = shadeOf(dir);
    int color = applyShade(colorIn, shade);
    int tile = (flagOn(F_USES_TEXTURES) && faceSet >= 0) ? setFaceTile(faceSet, dir) : 0;
    int adjRx = rx + (dir == 5 ? 1 : (dir == 4 ? -1 : 0));
    int adjRz = rz + (dir == 3 ? 1 : (dir == 2 ? -1 : 0));
    bool adjPresent = colPresent(adjRx, adjRz);
    if (!adjPresent || verticalSlices() == 0 || hasZeroHeight(pointData(adjRx, adjRz, 0)))
    {
        emitAdjQuad(dir, x, yMin, z, width, ySize, color, tile, material, blockId, 15, blockLight, topDrops, wmsIdx, false);
        return;
    }
    bool inputTransparent = colorAlpha(color) < 255 && transparencyEnabled;
    int yMax = yMin + ySize;
    bool onBorder = (dir == 4 && x == 0) || (dir == 2 && z == 0)
            || (dir == 5 && x == hdrI(H_SECTION_WIDTH)) || (dir == 3 && z == hdrI(H_SECTION_WIDTH));

    SegCtx ctx;
    ctx.dir = dir; ctx.x = x; ctx.z = z; ctx.width = width;
    ctx.yMin = yMin; ctx.yMax = yMax; ctx.topDrops = topDrops; ctx.wmsIdx = wmsIdx;
    ctx.inputTransparent = inputTransparent;
    ctx.blockId = blockId; ctx.blockLight = blockLight;
    ctx.color = color; ctx.tileId = tile; ctx.material = material;
    ctx.grassSideTileId = 0; ctx.grassOverlayTileId = 0;
    ctx.grassOverlayColor = color; ctx.grassSideColor = color; ctx.hasGrassOverlay = false;
    int gm = grassMode();
    if ((material == 13 || material == 11) && faceSet >= 0 && flagOn(F_USES_TEXTURES)
            && setTileCount(faceSet) > 7 && setFaceTile(faceSet, 6) != 0 && width == 1 && gm == 3)
    {
        ctx.grassSideTileId = setFaceTile(faceSet, 6);
        ctx.grassOverlayTileId = setFaceTile(faceSet, 7);
        if (material == 13)
        {
            ctx.color = applyShade(hdrI(H_DIRT_COLOR), shade);
            ctx.material = 5;
        }
        ctx.hasGrassOverlay = ctx.grassOverlayTileId != 0;
        ctx.grassSideColor = ctx.hasGrassOverlay ? ctx.color : applyShade(0xFFFFFFFF, shade);
    }

    int unsplitTopY = yMax;
    int start = firstIndexBelowY(adjRx, adjRz, yMax);
    for (int ai = start; ai < verticalSlices(); ai++)
    {
        DPoint adjPoint = pointData(adjRx, adjRz, ai);
        if (!doesExist(adjPoint)) { break; }
        int adjMinY = getYMin(adjPoint);
        if (hasZeroHeight(adjPoint)) { continue; }
        DPoint adjAbove = (ai > 0) ? pointData(adjRx, adjRz, ai - 1) : zeroPoint();
        DPoint adjBelow = (ai + 1 < verticalSlices()) ? pointData(adjRx, adjRz, ai + 1) : colVoid(adjRx, adjRz);
        if (!doesExist(adjBelow)) { adjBelow = colVoid(adjRx, adjRz); }
        int adjSet = -1;
        if (colModels(adjRx, adjRz))
        {
            int si = pointSetIndex(adjRx, adjRz, ai);
            if (si != 0xFFFF) { adjSet = si; }
        }
        unsplitTopY = addAdjPointSegmentsEmit(ctx, unsplitTopY, adjPoint, adjAbove, adjBelow, adjSet,
                onBorder, caveCullingMaxY, transparencyEnabled, inputTransparent, dataPointColor, material);
        if (adjMinY <= yMin) { break; }
    }
    DPoint voidPoint = colVoid(adjRx, adjRz);
    if (unsplitTopY > yMin && doesExist(voidPoint) && !hasZeroHeight(voidPoint))
    {
        unsplitTopY = addAdjPointSegmentsEmit(ctx, unsplitTopY, voidPoint, zeroPoint(), voidPoint, -1,
                onBorder, caveCullingMaxY, transparencyEnabled, inputTransparent, dataPointColor, material);
    }
    if (unsplitTopY > yMin)
    {
        emitVerticalFromSegments(ctx, yMin, unsplitTopY, 15, false);
    }
}

void emitAdjQuad(int dir, int x, int y, int z, int width, int height, int color, int tileId, int material,
        int blockId, int skyLight, int blockLight, int topDrops, int wmsIdx, bool usesModelUv)
{
    if (wmsIdx >= 0)
    {
        int code = setSidePieceCode(wmsIdx, dir);
        if (code >= 0)
        {
            if (code == 0) { return; }
            int blockX = (dir == 5) ? (x - width) : x;
            int blockZ = (dir == 3) ? (z - width) : z;
            int pass = (flagOn(F_DO_TRANSPARENCY) && colorAlpha(color) < 255) ? PASS_TRANSPARENT : PASS_OPAQUE;
            for (int blockY = y; blockY < y + height; blockY++)
            {
                int td = (blockY == y + height - 1) ? topDrops : 0;
                emitModelRecord(pass, blockX, blockY, blockZ, color, tileId, material, blockId, skyLight, blockLight,
                        dir, td, 0, 0, 0, code - 1, false);
            }
            return;
        }
    }
    emitBoxQuad(dir, x, y, z, width, height, color, tileId, material, blockId, skyLight, blockLight, topDrops, usesModelUv);
}

void emitSegCtx(int dir, int x, int y, int z, int width, int height, int color, int tileId, int material,
        int blockId, int skyLight, int blockLight, int topDrops, int wmsIdx, bool usesModelUv)
{
    emitAdjQuad(dir, x, y, z, width, height, color, tileId, material, blockId, skyLight, blockLight, topDrops, wmsIdx, usesModelUv);
}

// ---------------- fluid drops ----------------
float columnHeight(int rx, int rz, int materialId, int y)
{
    if (!colPresent(rx, rz)) { return -1.0f; }
    int firstSlice = firstIndexBelowY(rx, rz, y + 1);
    for (int i = firstSlice; i < verticalSlices(); i++)
    {
        DPoint data = pointData(rx, rz, i);
        if (!doesExist(data) || hasZeroHeight(data)) { break; }
        if (getYMax(data) <= y) { return 0.0f; }
        int dataMaterial = getMaterial(data);
        if (dataMaterial != materialId) { return (dataMaterial == 14) ? 0.0f : -1.0f; }
        if (getYMax(data) > y + 1) { return 1.0f; }
        if (i > 0 && isSameFluidOnTop(data, pointData(rx, rz, i - 1))) { return 1.0f; }
        return float(pointFluid(rx, rz, i)) / 9.0f;
    }
    return 0.0f;
}
float getWeight(float h) { return (h >= 0.8f) ? 10.0f : ((h >= 0.0f) ? 1.0f : 0.0f); }
float getCornerHeight(float height, float sideX, float sideZ, float diagonal)
{
    if (sideX >= 1.0f || sideZ >= 1.0f) { return 1.0f; }
    float weightedSum = 0.0f;
    float totalWeight = 0.0f;
    if (sideX > 0.0f || sideZ > 0.0f)
    {
        if (diagonal >= 1.0f) { return 1.0f; }
        weightedSum += getWeight(diagonal) * diagonal;
        totalWeight += getWeight(diagonal);
    }
    weightedSum += (getWeight(height) * height) + (getWeight(sideX) * sideX) + (getWeight(sideZ) * sideZ);
    totalWeight += getWeight(height) + getWeight(sideX) + getWeight(sideZ);
    return weightedSum / totalWeight;
}
int toDrop(float height)
{
    return min(int(floor((1.0f - height) * 16.0f + 0.5f)), 15);
}
int createCornerDrop(int rx, int rz, int i, DPoint data, DPoint topData)
{
    int materialId = getMaterial(data);
    int y = getYMax(data) - 1;
    if (pointWaterlogged(rx, rz, i)) { return 0; }
    // Center column height is already known from the current point and its slice above.
    float height = (i > 0 && isSameFluidOnTop(data, topData)) ? 1.0f : float(pointFluid(rx, rz, i)) / 9.0f;
    if (height >= 1.0f) { return 0; }
    float north = columnHeight(rx, rz - 1, materialId, y);
    float south = columnHeight(rx, rz + 1, materialId, y);
    float west = columnHeight(rx - 1, rz, materialId, y);
    float east = columnHeight(rx + 1, rz, materialId, y);
    float nw = getCornerHeight(height, west, north, columnHeight(rx - 1, rz - 1, materialId, y));
    float ne = getCornerHeight(height, east, north, columnHeight(rx + 1, rz - 1, materialId, y));
    float sw = getCornerHeight(height, west, south, columnHeight(rx - 1, rz + 1, materialId, y));
    float se = getCornerHeight(height, east, south, columnHeight(rx + 1, rz + 1, materialId, y));
    return (toDrop(nw) & 15) | ((toDrop(ne) & 15) << 4) | ((toDrop(sw) & 15) << 8) | ((toDrop(se) & 15) << 12);
}
int flowDirectionCompass(int cornerDrops)
{
    int nw = getCornerDrop(cornerDrops, false, false);
    int ne = getCornerDrop(cornerDrops, true, false);
    int sw = getCornerDrop(cornerDrops, false, true);
    int se = getCornerDrop(cornerDrops, true, true);
    int eastSlope = (ne + se) - (nw + sw);
    int southSlope = (sw + se) - (nw + ne);
    if (eastSlope == 0 && southSlope == 0) { return -1; }
    if (abs(eastSlope) > abs(southSlope)) { return (eastSlope > 0) ? 0 : 1; } // EAST=0, WEST=1
    return (southSlope > 0) ? 2 : 3; // SOUTH=2, NORTH=3
}

// ---------------- block models ----------------
void checkModelSide(int side, int blockY, int modelSet, int pointMinY, int pointMaxY, int skyLight,
        DPoint topData, DPoint bottomData, int topSet, int bottomSet, int rx, int rz,
        bool transparencyEnabled, bool waterlogged, out bool hidden, out int sideLight)
{
    int neighborSide = oppositeFace(side);
    if (side == 1)
    {
        sideLight = waterlogged ? getSkyLightInFluid(skyLight, pointMaxY, blockY) : skyLight;
        if (blockY + 1 < pointMaxY)
        {
            hidden = setFaceFull(modelSet, neighborSide) || sideHiddenBy(modelSet, modelSet, side);
        }
        else
        {
            hidden = (getYMin(topData) == pointMaxY) && neighborHidesSide(topData, topSet, modelSet, side);
        }
        return;
    }
    if (side == 0)
    {
        sideLight = doesExist(bottomData) ? getLightSky(bottomData) : 0;
        if (blockY > pointMinY)
        {
            hidden = setFaceFull(modelSet, neighborSide) || sideHiddenBy(modelSet, modelSet, side);
        }
        else
        {
            hidden = (getYMax(bottomData) == pointMinY) && neighborHidesSide(bottomData, bottomSet, modelSet, side);
        }
        return;
    }
    int adjRx = rx + (side == 5 ? 1 : (side == 4 ? -1 : 0));
    int adjRz = rz + (side == 3 ? 1 : (side == 2 ? -1 : 0));
    if (!colPresent(adjRx, adjRz))
    {
        hidden = false;
        sideLight = 15;
        return;
    }
    bool adjUsable = colModels(adjRx, adjRz);
    int firstSlice = firstIndexBelowY(adjRx, adjRz, blockY + 1);
    for (int ai = firstSlice; ai < verticalSlices(); ai++)
    {
        DPoint adjPoint = pointData(adjRx, adjRz, ai);
        if (!doesExist(adjPoint)) { break; }
        if (getYMax(adjPoint) <= blockY) { hidden = false; sideLight = getLightSky(adjPoint); return; }
        if (getYMin(adjPoint) <= blockY)
        {
            int adjSet = -1;
            if (adjUsable)
            {
                int si = pointSetIndex(adjRx, adjRz, ai);
                if (si != 0xFFFF) { adjSet = si; }
            }
            hidden = neighborHidesSide(adjPoint, adjSet, modelSet, side);
            int adjSky = getLightSky(adjPoint);
            if (isFluidData(adjPoint)) { adjSky = getSkyLightInFluid(adjSky, getYMax(adjPoint), blockY); }
            sideLight = hidden ? 0 : adjSky;
            return;
        }
    }
    hidden = false;
    sideLight = 15;
}
float horizontalModelOffset(uint seed, float maxOffset)
{
    float seedFraction = float(int(seed & 0xFu)) / 15.0f;
    float offset = (seedFraction - 0.5f) * 0.5f;
    return clamp(offset, -maxOffset, maxOffset);
}
float verticalModelOffset(uint seed, float maxOffset)
{
    float seedFraction = float(int((seed >> 4u) & 0xFu)) / 15.0f;
    return (seedFraction - 1.0f) * maxOffset;
}
void emitModels(int rx, int rz, int localX, int localZ, int minY, int pointMaxY, int modelSet,
        int material, int blockId, int skyLight, int blockLight, int color, int topDrops,
        DPoint topData, DPoint bottomData, int topSet, int bottomSet)
{
    bool waterlogged = setWaterlogged(modelSet);
    bool transparencyEnabled = flagOn(F_DO_TRANSPARENCY);
    int worldX = hdrI(H_MIN_X) + localX;
    int worldZ = hdrI(H_MIN_Z) + localZ;
    // 32-bit wrap arithmetic; the low 32 bits match the 64-bit Java seed, and only bits 16..27 are used
    uint seed = (uint(worldX) * 3129871u) ^ (uint(worldZ) * 116129781u);
    seed = (seed * seed * 42317861u) + (seed * 11u);
    seed = seed >> 16u;
    float maxH = setMaxH(modelSet);
    float maxV = setMaxV(modelSet);
    int offX = int(floor(horizontalModelOffset(seed, maxH) * 256.0f + 0.5f));
    int offY = int(floor(verticalModelOffset(seed, maxV) * 256.0f + 0.5f));
    int offZ = int(floor(horizontalModelOffset(seed >> 8u, maxH) * 256.0f + 0.5f));
    bool useTextures = flagOn(F_USES_TEXTURES);
    int quadStart = setModelStart(modelSet);
    int quadCount = setModelCount(modelSet);
    float sat = saturation();
    float bright = brightness();
    bool flatNearSide = setFlatNearSide(modelSet);
    for (int blockY = pointMaxY - 1; blockY >= minY; blockY--)
    {
        bool hidden[6];
        int sideLight[6];
        for (int side = 0; side < 6; side++)
        {
            bool h; int l;
            checkModelSide(side, blockY, modelSet, minY, pointMaxY, skyLight, topData, bottomData,
                    topSet, bottomSet, rx, rz, transparencyEnabled, waterlogged, h, l);
            hidden[side] = h; sideLight[side] = l;
        }
        int brightest = 0;
        for (int side = 0; side < 6; side++) { brightest = max(brightest, sideLight[side]); }
        for (int q = 0; q < quadCount; q++)
        {
            int mi = quadStart + q;
            int cull = mqCullDir(mi);
            if (cull != 7 && hidden[cull]) { continue; }
            int quadColor = color;
            int mc = mqColor(mi);
            if (mc != 0)
            {
                int qc = applyColorSettings(mc, sat, bright);
                quadColor = colorSetAlpha(qc, colorAlpha(color));
            }
            int shadeDir = mqShadeDir(mi);
            quadColor = applyShade(quadColor, shadeOf(shadeDir));
            int tileId = useTextures ? mqTile(mi) : 0;
            int quadSky = (cull != 7) ? sideLight[cull] : brightest;
            int pass;
            if (flagOn(F_DO_TRANSPARENCY) && colorAlpha(quadColor) < 255) { pass = PASS_TRANSPARENT; }
            else if (mqAO(mi)) { pass = PASS_OPAQUE; }
            else { pass = PASS_NOSSAO; }
            emitModelRecord(pass, localX, blockY, localZ, quadColor, tileId, material, blockId,
                    quadSky, blockLight, shadeDir, 0, offX, offY, offZ, mqTableIndex(mi), flatNearSide);
        }
    }
}

// ---------------- box faces ----------------
int faceColorFor(int faceSet, int material, int lodColor, int face)
{
    if (faceSet < 0 || !flagOn(F_USES_TEXTURES) || material == 13) { return lodColor; }
    int fc = setFaceColor(faceSet, face);
    if (fc == 0) { return lodColor; }
    int c = applyColorSettings(fc, saturation(), brightness());
    return colorSetAlpha(c, colorAlpha(lodColor));
}
void buildBox(int rx, int rz, int localX, int minY, int localZ, int blockWidth, int height,
        int colorIn, DPoint data, DPoint topData, DPoint bottomData, int faceSet, int material,
        int blockId, int skyLight, int blockLight, int topSet, int bottomSet, int topDrops, int wmsIdx)
{
    int maxX = localX + blockWidth;
    int maxY = minY + height;
    int maxZ = localZ + blockWidth;
    int skyLightTop = skyLight;
    int skyLightBottom = doesExist(bottomData) ? getLightSky(bottomData) : 0;
    bool transparencyEnabled = flagOn(F_DO_TRANSPARENCY);
    bool isTransparent = colorAlpha(colorIn) < 255 && transparencyEnabled;
    bool overVoid = !doesExist(bottomData);
    bool isTopTransparent = getAlpha(topData) < 255 && transparencyEnabled;
    bool isBottomTransparent = getAlpha(bottomData) < 255 && transparencyEnabled;
    int caveCullingMaxY = hdrI(H_CAVE_CULL_MAX_Y);
    int rawColor = getColor(data);
    int color = colorIn;
    if (!doesExist(bottomData)) { color = colorSetAlpha(color, 255); }
    if (material == 14) { return; }
    bool faceTilesOn = flagOn(F_USES_TEXTURES) && faceSet >= 0;
    int upTile = 0;
    if (faceTilesOn)
    {
        upTile = (setTileCount(faceSet) > 1) ? setFaceTile(faceSet, 1) : 0;
        if (topDrops != 0 && setTileCount(faceSet) > 6)
        {
            int fd = flowDirectionCompass(topDrops);
            if (fd >= 0) { upTile = setFaceTile(faceSet, 6 + fd); }
        }
    }
    // top face
    {
        bool skipTop = doesExist(topData)
                && getYMin(topData) == maxY
                && (!isTopTransparent || (isTransparent && isSameTransparentBlock(topData, rawColor, material)))
                && topDrops == 0
                && hasFullFace(topSet, 0);
        if (!skipTop)
        {
            int topBase = faceColorFor(faceSet, material, color, 1);
            emitBoxQuad(1, localX, maxY, localZ, blockWidth, blockWidth, applyShade(topBase, shadeOf(1)),
                    upTile, material, blockId, skyLightTop, blockLight, topDrops, false);
        }
    }
    // bottom face
    {
        bool skipBottom = doesExist(bottomData)
                && getYMax(bottomData) == minY
                && (!isBottomTransparent || (isTransparent && isSameTransparentBlock(bottomData, rawColor, material)))
                && !(isFluidData(bottomData) && getMaterial(bottomData) != material)
                && hasFullFace(bottomSet, 1);
        if (!skipBottom)
        {
            int bottomBase = faceColorFor(faceSet, material, color, 0);
            int bottomTile = faceTilesOn ? setFaceTile(faceSet, 0) : 0;
            emitBoxQuad(0, localX, minY, localZ, blockWidth, blockWidth, applyShade(bottomBase, shadeOf(0)),
                    bottomTile, material, blockId, skyLightBottom, blockLight, 0, false);
        }
    }
    // north
    {
        int c = faceColorFor(faceSet, material, color, 2);
        buildSideFace(2, localX, minY, localZ, blockWidth, height, c, faceSet, material, blockId, blockLight,
                topDrops, wmsIdx, rx, rz, caveCullingMaxY, transparencyEnabled, rawColor);
    }
    // south
    {
        int c = faceColorFor(faceSet, material, color, 3);
        buildSideFace(3, localX, minY, maxZ, blockWidth, height, c, faceSet, material, blockId, blockLight,
                topDrops, wmsIdx, rx, rz, caveCullingMaxY, transparencyEnabled, rawColor);
    }
    // west
    {
        int c = faceColorFor(faceSet, material, color, 4);
        buildSideFace(4, localX, minY, localZ, blockWidth, height, c, faceSet, material, blockId, blockLight,
                topDrops, wmsIdx, rx, rz, caveCullingMaxY, transparencyEnabled, rawColor);
    }
    // east
    {
        int c = faceColorFor(faceSet, material, color, 5);
        buildSideFace(5, maxX, minY, localZ, blockWidth, height, c, faceSet, material, blockId, blockLight,
                topDrops, wmsIdx, rx, rz, caveCullingMaxY, transparencyEnabled, rawColor);
    }
}

// ---------------- main ----------------
[shader("compute")]
[numthreads(64, 1, 1)]
void meshMain(uint3 dispatchThreadId : SV_DispatchThreadID, uint3 groupThreadId : SV_GroupThreadID)
{
    uint globalTid = dispatchThreadId.x;
    uint jobIndex = globalTid / 4096u;
    if (jobIndex >= mpPush.jobCount) { return; }
    int tid = int(globalTid & 4095u);
    int lane = int(groupThreadId.x);
    {
        DescriptorHandle<StructuredBuffer<uint>> jobCounts =
            (DescriptorHandle<StructuredBuffer<uint>>)mpPush.meshCounts;
        uint jobBase = mpPush.jobTableWord + jobIndex * 2u;
        mp.baseWord = (*jobCounts)[jobBase];
        mp.slot = (*jobCounts)[jobBase + 1u];
        mp.arenaSlabs = mpPush.arenaSlabs;
        mp.meshCounts = mpPush.meshCounts;
        mp.meshInput = mpPush.meshInput;
    }
    int relX = tid & 63;
    int relZ = tid >> 6;
    for (int p = 0; p < 3; p++)
    {
        gPassMinY[p] = 0x7FFFFFFF;
        gPassMaxY[p] = int(0x80000000);
    }
    bool active = tid < 4096 && colPresent(relX, relZ);
    int slices = active ? verticalSlices() : 0;
    if (active && slices > 0)
    {
        DPoint first = pointData(relX, relZ, 0);
        if (doesExist(first) && !hasZeroHeight(first))
        {
            int blockWidth = hdrI(H_BLOCK_WIDTH);
            int localX = relX * blockWidth;
            int localZ = relZ * blockWidth;
            bool modelsInColumn = colModels(relX, relZ);
            bool lowerFluid = flagOn(F_LOWER_FLUID);
            int waterSet = hdrI(H_WATER_SET);
            int waterBlockId = hdrI(H_WATER_BLOCK_ID);
            for (int i = 0; i < slices; i++)
            {
                DPoint data = pointData(relX, relZ, i);
                if (hasZeroHeight(data) || !doesExist(data)) { break; }
                int minY = getYMin(data);
                int pointMaxY = getYMax(data);
                int blockMaxY = pointMaxY - minY;
                if (blockMaxY == 0) { continue; }
                if (blockMaxY < 0) { break; }
                DPoint topData = (i - 1) >= 0 ? pointData(relX, relZ, i - 1) : zeroPoint();
                DPoint bottomData = (i + 1) < slices ? pointData(relX, relZ, i + 1) : colVoid(relX, relZ);
                if (!doesExist(bottomData)) { bottomData = colVoid(relX, relZ); }
                int material = getMaterial(data);
                int skyLight = getLightSky(data);
                int blockLight = getLightBlock(data);
                int blockId = pointBlockId(relX, relZ, i);
                int renderSet = pointSetIndex(relX, relZ, i);
                if (renderSet == 0xFFFF) { renderSet = -1; }
                int modelSet = -1;
                if (modelsInColumn && renderSet >= 0 && setModelCount(renderSet) > 0) { modelSet = renderSet; }
                int faceSet = renderSet;
                if (modelSet >= 0 && setWaterlogged(modelSet)) { faceSet = waterSet; }
                int topSet = -1;
                int bottomSet = -1;
                if (modelsInColumn)
                {
                    if (i > 0)
                    {
                        int si = pointSetIndex(relX, relZ, i - 1);
                        if (si != 0xFFFF) { topSet = si; }
                    }
                    if ((i + 1) < slices && doesExist(pointData(relX, relZ, i + 1)))
                    {
                        int si = pointSetIndex(relX, relZ, i + 1);
                        if (si != 0xFFFF) { bottomSet = si; }
                    }
                }
                int topDrops = 0;
                if (lowerFluid && isFluidData(data)) { topDrops = createCornerDrop(relX, relZ, i, data, topData); }
                int color = applyColorSettings(getColor(data), saturation(), brightness());
                int rawColor = getColor(data);
                if (modelSet >= 0)
                {
                    bool waterlogged = setWaterlogged(modelSet);
                    int modelColor = waterlogged ? colorSetAlpha(color, 255) : color;
                    emitModels(relX, relZ, localX, localZ, minY, pointMaxY, modelSet, material, blockId,
                            skyLight, blockLight, modelColor, topDrops, topData, bottomData, topSet, bottomSet);
                    if (!waterlogged) { continue; }
                }
                int boxBlockId = (modelSet >= 0) ? waterBlockId : blockId;
                buildBox(relX, relZ, localX, minY, localZ, blockWidth, blockMaxY, color, data, topData, bottomData,
                        faceSet, material, boxBlockId, skyLight, blockLight, topSet, bottomSet, topDrops, modelSet);
            }
        }
    }

    for (int p = 0; p < 3; p++)
    {
        gGroupMinY[p * 64 + lane] = gPassMinY[p];
        gGroupMaxY[p * 64 + lane] = gPassMaxY[p];
    }
    GroupMemoryBarrierWithGroupSync();
    for (int offset = 32; offset > 0; offset >>= 1)
    {
        for (int p = 0; p < 3; p++)
        {
            if (lane < offset)
            {
                gGroupMinY[p * 64 + lane] = min(gGroupMinY[p * 64 + lane], gGroupMinY[p * 64 + lane + offset]);
                gGroupMaxY[p * 64 + lane] = max(gGroupMaxY[p * 64 + lane], gGroupMaxY[p * 64 + lane + offset]);
            }
        }
        GroupMemoryBarrierWithGroupSync();
    }
    if (lane == 0)
    {
        DescriptorHandle<RWStructuredBuffer<int>> counts = (DescriptorHandle<RWStructuredBuffer<int>>)mp.meshCounts;
        uint slotBase = mp.slot * uint(SLOT_COUNTER_WORDS);
        for (int p = 0; p < 3; p++)
        {
            int mn = gGroupMinY[p * 64];
            int mx = gGroupMaxY[p * 64];
            if (mn <= mx)
            {
                InterlockedMin((*counts)[slotBase + uint(SLOT_MIN_Y_WORD + p)], mn);
                InterlockedMax((*counts)[slotBase + uint(SLOT_MAX_Y_WORD + p)], mx);
            }
        }
    }
}
