// Stage 4b-2: GPU render transform. One workgroup (1 thread) per 66x66 padded column.
// Inputs: GPS1 padded section, packed block attribute table, packed tint table, config params.
// Output: GRS1 render columns (header + 66x66 column table + vertical-slice render points + attrs).

struct RenderTransformPush
{
    uint2 sectionBuf;
    uint2 blockBuf;
    uint2 tintBuf;
    uint2 outputBuf;
    uint2 paramBuf;
    uint pad0;
    uint pad1;
};
[[vk::push_constant]] RenderTransformPush p;

static const uint WIDTH = 66u;
static const uint GRID_COLUMNS = WIDTH * WIDTH;
static const uint HEADER_WORDS = 32u;
static const uint COLUMN_TABLE_WORDS = 4u;
static const uint POINT_WORDS = 4u;
static const uint COLUMN_TABLE_OFFSET = HEADER_WORDS;
static const uint POINTS_OFFSET = HEADER_WORDS + GRID_COLUMNS * COLUMN_TABLE_WORDS;
static const uint MAX_POINTS = 512u;
static const uint MAX_NODES = 1023u;
static const uint NULL_LINK = 0xFFFFu;

static const uint GRS_MAGIC = 0x31535247u;
static const uint GRS_VERSION = 1u;
static const uint GRS_FLAG_EMPTY = 1u;
static const uint GRS_FLAG_HAS_SET_IDS = 2u;
static const uint GRS_FLAG_USES_TEXTURES = 4u;
static const uint GRS_FLAG_ERROR = 8u;
static const uint GRS_FLAG_MODELS_DRAWN = 16u;
static const uint COLUMN_FLAG_PRESENT = 1u;
static const uint COLUMN_FLAG_MODELS = 2u;

static const uint SEC_H_FLAGS = 2u;
static const uint SEC_H_COLUMN_TABLE = 15u;

static const uint P_DETAIL = 0u;
static const uint P_SECTION_X = 1u;
static const uint P_SECTION_Z = 2u;
static const uint P_MIN_Y = 3u;
static const uint P_HEIGHT = 4u;
static const uint P_MAX_SLICES = 5u;
static const uint P_BIOME_COUNT = 6u;
static const uint P_BLOCK_REF_COUNT = 7u;
static const uint P_RADIUS = 8u;
static const uint P_CAVE_CULL_MAX_Y = 9u;
static const uint P_FLAGS = 10u;
static const uint P_NEIGHBOR_MASK = 11u;

static const uint CFG_CAVE_CULLING = 1u;
static const uint CFG_IGNORE_NON_COLLIDING = 2u;
static const uint CFG_COLOR_BELOW_AVOIDED = 4u;
static const uint CFG_MODELS_DRAWN = 8u;
static const uint CFG_HAS_SET_IDS = 16u;
static const uint CFG_USES_TEXTURES = 32u;

static const uint F_AIR = 1u;
static const uint F_SOLID = 2u;
static const uint F_LIQUID = 4u;
static const uint F_OPAQUE = 8u;
static const uint F_WATERLOGGED = 16u;
static const uint F_ICE = 32u;
static const uint F_IGNORED = 64u;
static const uint F_CAVE_IGNORED = 128u;
static const uint F_SNOW = 256u;
static const uint F_WATER_SURFACE = 512u;
static const uint F_WATER_SUBSURFACE = 1024u;

static const uint BFLAG_USES_MODEL = 1u << 8;
static const uint BFLAG_NEEDS_POST_TINT = 1u << 10;

static const uint MAT_LAVA = 6u;
static const uint MAT_SNOW = 8u;
static const uint MAT_WATER = 12u;
static const uint MAT_AIR = 14u;

//=================//
// input accessors //
//=================//

uint secGet(uint i)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.sectionBuf;
    return (*b)[i];
}
uint blockWord(uint i)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.blockBuf;
    return (*b)[i];
}
uint tintWord(uint i)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.tintBuf;
    return (*b)[i];
}
uint param(uint i)
{
    DescriptorHandle<StructuredBuffer<uint>> b = (DescriptorHandle<StructuredBuffer<uint>>)p.paramBuf;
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
void markError()
{
    gError = 2u;
}

//============================//
// shared workgroup scratch   //
//============================//

groupshared uint gIn0[MAX_POINTS];
groupshared uint gIn1[MAX_POINTS];
groupshared uint gRendLo[MAX_POINTS];
groupshared uint gRendHi[MAX_POINTS];
groupshared uint gNodeLo[MAX_NODES];
groupshared uint gNodeHi[MAX_NODES];
groupshared uint gLinkLo[MAX_NODES];
groupshared uint gLinkHi[MAX_NODES];
groupshared uint gSort[MAX_NODES];
groupshared uint gModelBits[32];
groupshared uint gVoidLo;
groupshared uint gVoidHi;
groupshared uint gError;
groupshared uint gLowest;
groupshared uint gHighest;
groupshared uint gSmallest;
groupshared uint gBiggest;
groupshared uint gSizeWithAir;
groupshared uint gSizeWithoutAir;

//=================//
// point bit layout//
//=================//

int pYMax(uint2 d) { return int((d.x >> 20) & 0xFFFu); }
int pYMin(uint2 d) { return int((d.x >> 8) & 0xFFFu); }
uint pSky(uint2 d) { return d.x & 0xFu; }
uint pBlockLight(uint2 d) { return (d.x >> 4) & 0xFu; }
uint pAlphaNibble(uint2 d) { return (d.y >> 24) & 0xFu; }
uint pAlpha(uint2 d) { return (pAlphaNibble(d) << 4) | 0xFu; }
bool pVisible(uint2 d) { return pAlphaNibble(d) != 0u; }
bool pExists(uint2 d) { return d.x != 0u || d.y != 0u; }
bool pHasZeroHeight(uint2 d) { return (d.x >> 8) == 0u; }
uint pRed(uint2 d) { return (d.y >> 16) & 0xFFu; }
uint pGreen(uint2 d) { return (d.y >> 8) & 0xFFu; }
uint pBlue(uint2 d) { return d.y & 0xFFu; }
uint pMaterial(uint2 d) { return (d.y >> 28) & 0xFu; }

uint2 setYMin(uint2 d, int minY)
{
    d.x = (d.x & ~(0xFFFu << 8)) | ((uint(minY) & 0xFFFu) << 8);
    return d;
}
uint2 createPoint(uint alpha, uint red, uint green, uint blue, int maxY, int minY, uint sky, uint blockLight, uint material)
{
    uint2 d;
    d.x = ((uint(maxY) & 0xFFFu) << 20) | ((uint(minY) & 0xFFFu) << 8) | ((blockLight & 0xFu) << 4) | (sky & 0xFu);
    d.y = (((alpha >> 4) & 0xFu) << 24) | ((red & 0xFFu) << 16) | ((green & 0xFFu) << 8) | (blue & 0xFFu) | ((material & 0xFu) << 28);
    return d;
}
uint2 createColorPoint(int maxY, int minY, uint color, uint sky, uint blockLight, uint material)
{
    return createPoint((color >> 24) & 0xFFu, (color >> 16) & 0xFFu, (color >> 8) & 0xFFu, color & 0xFFu, maxY, minY, sky, blockLight, material);
}

//=================//
// color helpers   //
//=================//

uint getAlpha(uint c) { return (c >> 24) & 0xFFu; }
uint getRed(uint c) { return (c >> 16) & 0xFFu; }
uint getGreen(uint c) { return (c >> 8) & 0xFFu; }
uint getBlue(uint c) { return c & 0xFFu; }
uint argbToInt(uint a, uint r, uint g, uint b) { return (a << 24) | (r << 16) | (g << 8) | b; }
uint setAlphaFull(uint c) { return (255u << 24) | (c & 0xFFFFFFu); }
uint multiplyARGBwithRGB(uint argb, uint rgb)
{
    return (getAlpha(argb) << 24)
            | (((getRed(argb) * getRed(rgb)) / 255u) << 16)
            | (((getGreen(argb) * getGreen(rgb)) / 255u) << 8)
            | ((getBlue(argb) * getBlue(rgb)) / 255u);
}
uint tintWaterColor(uint waterColor, uint blockColor)
{
    if (getAlpha(blockColor) == 0u) return waterColor;
    return argbToInt(getAlpha(waterColor),
            (getRed(blockColor) + getRed(waterColor)) / 2u,
            (getGreen(blockColor) + getGreen(waterColor)) / 2u,
            (getBlue(blockColor) + getBlue(waterColor)) / 2u);
}

//=================//
// attribute table //
//=================//

struct Attr
{
    uint flags;
    uint opacity;
    uint materialId;
    uint fluidAmount;
    bool usesModel;
    bool needsPostTint;
    uint setId;
    uint blockId;
    uint baseColor;
    uint fullFaceMask;
};

Attr fetchAttr(int ref, uint waterIndex)
{
    if (ref < 0) ref = int(waterIndex);
    uint base = uint(ref) * 8u;
    Attr a;
    a.flags = blockWord(base + 0u);
    a.opacity = blockWord(base + 1u);
    a.materialId = blockWord(base + 2u);
    uint w3 = blockWord(base + 3u);
    a.fluidAmount = w3 & 0xFFu;
    a.usesModel = (w3 & BFLAG_USES_MODEL) != 0u;
    a.needsPostTint = (w3 & BFLAG_NEEDS_POST_TINT) != 0u;
    a.setId = blockWord(base + 4u) & 0xFFFFu;
    a.blockId = blockWord(base + 5u);
    a.baseColor = blockWord(base + 6u);
    a.fullFaceMask = blockWord(base + 7u);
    return a;
}
uint tintColor(int ref, uint biome, uint waterIndex, uint biomeCount)
{
    if (ref < 0) ref = int(waterIndex);
    return tintWord(uint(ref) * biomeCount + biome);
}

struct Cfg
{
    int detail;
    int sectionX;
    int sectionZ;
    int minY;
    int height;
    int radius;
    int caveMaxY;
    int maxSlices;
    bool caveCulling;
    bool ignoreNonColliding;
    bool colorBelowAvoided;
    bool modelsDrawn;
    bool hasSetIds;
    bool usesTextures;
    uint biomeCount;
    uint waterIndex;
};

uint sectionColumnTable() { return secGet(SEC_H_COLUMN_TABLE); }

int biomeAtPadded(uint px, uint pz, int relY)
{
    uint entry = sectionColumnTable() + (px + pz * WIDTH) * 2u;
    uint start = secGet(entry);
    uint count = secGet(entry + 1u) & 0xFFFFu;
    for (uint i = 0u; i < count; i++)
    {
        uint w0 = secGet(start + i * 2u);
        uint w1 = secGet(start + i * 2u + 1u);
        int h = int(w1 & 0xFFFu);
        int minY = int((w1 >> 12) & 0xFFFu);
        if (minY <= relY && relY < minY + h)
        {
            return int((w0 >> 16) & 0xFFFFu);
        }
    }
    return -1;
}

uint resolveColor(Cfg cfg, int attrRef, uint gx, uint gz, int biomeIdx, int topYRel)
{
    Attr a = fetchAttr(attrRef, cfg.waterIndex);
    if (!a.needsPostTint) return a.baseColor;
    int blockWidth = 1 << cfg.detail;
    uint tint;
    if (cfg.radius <= 0 || blockWidth > cfg.radius)
    {
        tint = tintColor(attrRef, uint(biomeIdx), cfg.waterIndex, cfg.biomeCount);
    }
    else
    {
        int colX = int(gx) - 1;
        int colZ = int(gz) - 1;
        bool centerCol = (gx >= 1u && gx <= 64u && gz >= 1u && gz <= 64u);
        bool xEdge = (gx == 0u || gx == 65u);
        bool zEdge = (gz == 0u || gz == 65u);
        int relY = topYRel - 1;
        uint sumR = 0u;
        uint sumG = 0u;
        uint sumB = 0u;
        uint cnt = 0u;
        for (int dx = -cfg.radius; dx <= cfg.radius; dx++)
        {
            int relX = (colX * blockWidth + dx) >> cfg.detail;
            // The old CPU path transforms each neighbor edge strip from a data source
            // with only that one edge column/row populated: edge columns sample along
            // their strip only; corner columns sample only themselves.
            bool okX;
            if (centerCol) { okX = relX >= 0 && relX < 64; }
            else if (xEdge) { okX = (relX == colX); }
            else { okX = relX >= 0 && relX < 64; }
            if (!okX) continue;
            for (int dz = -cfg.radius; dz <= cfg.radius; dz++)
            {
                int relZ = (colZ * blockWidth + dz) >> cfg.detail;
                bool okZ;
                if (centerCol) { okZ = relZ >= 0 && relZ < 64; }
                else if (zEdge) { okZ = (relZ == colZ); }
                else { okZ = relZ >= 0 && relZ < 64; }
                if (!okZ) continue;
                int sampleBiome = biomeAtPadded(uint(relX + 1), uint(relZ + 1), relY);
                if (sampleBiome < 0) continue;
                uint sampleTint = tintColor(attrRef, uint(sampleBiome), cfg.waterIndex, cfg.biomeCount);
                if (sampleTint == 0xFFFFFFFFu) return a.baseColor;
                sumR += (sampleTint >> 16) & 0xFFu;
                sumG += (sampleTint >> 8) & 0xFFu;
                sumB += sampleTint & 0xFFu;
                cnt++;
            }
        }
        if (cnt == 0u) tint = tintColor(attrRef, uint(biomeIdx), cfg.waterIndex, cfg.biomeCount);
        else tint = argbToInt(255u, sumR / cnt, sumG / cnt, sumB / cnt);
    }
    if (tint == 0xFFFFFFFFu) return a.baseColor;
    return multiplyARGBwithRGB(a.baseColor, tint);
}

//==================//
// column transform //
//==================//

bool isReplacedWithWater(Cfg cfg, bool modelsInThisColumn, uint fullIndex, uint count)
{
    uint id = gIn0[fullIndex] & 0xFFFFu;
    Attr a = fetchAttr(int(id), cfg.waterIndex);
    if (modelsInThisColumn && a.usesModel) return false;
    if ((a.flags & F_WATER_SUBSURFACE) == 0u) return false;
    if (fullIndex == 0u) return true;
    uint aboveId = gIn0[fullIndex - 1u] & 0xFFFFu;
    uint aboveFlags = blockWord(aboveId * 8u);
    return (aboveFlags & F_AIR) != 0u || (aboveFlags & F_WATER_SURFACE) != 0u;
}
bool isDrawnAsModel(Cfg cfg, bool modelsInThisColumn, int blockRef)
{
    if (!modelsInThisColumn || blockRef == -2) return false;
    return fetchAttr(blockRef, cfg.waterIndex).usesModel;
}
bool isFaceFull(Cfg cfg, int blockRef, uint faceIndex)
{
    Attr a = fetchAttr(blockRef, cfg.waterIndex);
    return (a.fullFaceMask & (1u << faceIndex)) != 0u;
}
bool isModelPred(Cfg cfg, bool modelsInThisColumn, uint count, uint2 data)
{
    if (!modelsInThisColumn) return false;
    int blockY = pYMax(data) - 1;
    int low = 0;
    int high = int(count) - 1;
    while (low <= high)
    {
        int middle = (low + high) >> 1;
        uint w1 = gIn1[uint(middle)];
        int bottomY = int((w1 >> 12) & 0xFFFu);
        int h = int(w1 & 0xFFFu);
        if (blockY < bottomY) low = middle + 1;
        else if (blockY >= bottomY + h) high = middle - 1;
        else
        {
            uint bid = gIn0[uint(middle)] & 0xFFFFu;
            return fetchAttr(int(bid), cfg.waterIndex).usesModel;
        }
    }
    return false;
}
void setVoidAir(uint renderDataIndex, int bottomY, int blockHeight, uint sky, uint blockLight)
{
    uint maxY = uint(bottomY + blockHeight);
    if (renderDataIndex > 0u)
    {
        uint2 last = uint2(gRendLo[renderDataIndex - 1u], gRendHi[renderDataIndex - 1u]);
        if (last.x != 0u || last.y != 0u) maxY = uint(pYMin(last));
    }
    uint2 d = createPoint(0u, 0u, 0u, 0u, int(maxY), 0, sky, blockLight, MAT_AIR);
    gVoidLo = d.x;
    gVoidHi = d.y;
}
int blockAtY(uint start, uint count, int blockY)
{
    int low = 0;
    int high = int(count) - 1;
    while (low <= high)
    {
        int middle = (low + high) >> 1;
        uint w0 = secGet(start + uint(middle) * 2u);
        uint w1 = secGet(start + uint(middle) * 2u + 1u);
        int bottomY = int((w1 >> 12) & 0xFFFu);
        int h = int(w1 & 0xFFFu);
        if (blockY < bottomY) low = middle + 1;
        else if (blockY >= bottomY + h) high = middle - 1;
        else return int(w0 & 0xFFFFu);
    }
    return -1;
}
uint sideLight(Cfg cfg, Attr cur, int ax, int az, int blockY, uint faceIndex, uint gx, uint gz)
{
    if ((cur.fullFaceMask & (1u << faceIndex)) != 0u) return 0u;
    bool centerCol = (gx >= 1u && gx <= 64u && gz >= 1u && gz <= 64u);
    bool ok;
    if (centerCol)
    {
        ok = ax >= 1 && ax < 65 && az >= 1 && az < 65;
    }
    else
    {
        bool xEdge = (gx == 0u || gx == 65u);
        bool zEdge = (gz == 0u || gz == 65u);
        if (xEdge && zEdge) { ok = false; }
        else if (xEdge) { ok = (ax == int(gx) && az >= 1 && az < 65); }
        else { ok = (az == int(gz) && ax >= 1 && ax < 65); }
    }
    if (!ok) return 0u;
    uint entry = sectionColumnTable() + (uint(ax) + uint(az) * WIDTH) * 2u;
    uint start = secGet(entry);
    uint count = secGet(entry + 1u) & 0xFFFFu;
    int adjBlock = blockAtY(start, count, blockY);
    if (adjBlock < 0) return 0u;
    Attr adj = fetchAttr(adjBlock, cfg.waterIndex);
    if (adj.opacity != 0u) return 0u;
    for (uint i = 0u; i < count; i++)
    {
        uint w1 = secGet(start + i * 2u + 1u);
        int bottomY = int((w1 >> 12) & 0xFFFu);
        if (bottomY <= blockY)
        {
            int sky = int((w1 >> 24) & 0xFu);
            return (sky > 1) ? uint(sky - 1) : 0u;
        }
    }
    return 0u;
}
uint getSideSkyLight(Cfg cfg, int attrRef, uint gx, uint gz, int blockY)
{
    Attr cur = fetchAttr(attrRef, cfg.waterIndex);
    int x = int(gx);
    int z = int(gz);
    uint best = 0u;
    best = max(best, sideLight(cfg, cur, x + 1, z, blockY, 5u, gx, gz));
    best = max(best, sideLight(cfg, cur, x - 1, z, blockY, 4u, gx, gz));
    best = max(best, sideLight(cfg, cur, x, z + 1, blockY, 3u, gx, gz));
    best = max(best, sideLight(cfg, cur, x, z - 1, blockY, 2u, gx, gz));
    return best;
}

void transformColumn(Cfg cfg, uint gx, uint gz, bool isCenter, bool modelsInThisColumn, uint count)
{
    bool isColumnVoid = true;
    uint lastColor = 0u;
    int lastBottom = -10000;
    int lastBlockId = -2;
    uint lastBlockFlags = 0u;
    uint lastBlockMaterial = 0u;
    bool airAfterLastBlock = false;
    int colorToApply = -1;
    int skyToApply = -1;
    int blockLightToApply = -1;
    uint renderDataIndex = 0u;
    for (uint fullIndex = 0u; fullIndex < count; fullIndex++)
    {
        uint w0 = gIn0[fullIndex];
        uint w1 = gIn1[fullIndex];
        int bottomY = int((w1 >> 12) & 0xFFFu);
        int blockHeight = int(w1 & 0xFFFu);
        int topY = bottomY + blockHeight;
        int biomeIdx = int(w0 >> 16);
        int blockLight = int((w1 >> 28) & 0xFu);
        int skyLight = int((w1 >> 24) & 0xFu);
        bool replacedWithWater = isReplacedWithWater(cfg, modelsInThisColumn, fullIndex, count);
        int blockId = int(w0 & 0xFFFFu);
        int attrRef = blockId;
        Attr attrs = fetchAttr(attrRef, cfg.waterIndex);
        uint blockFlags = attrs.flags;
        uint blockMaterial = attrs.materialId;
        if ((blockFlags & F_AIR) != 0u)
        {
            colorToApply = -1;
            skyToApply = -1;
            blockLightToApply = -1;
            airAfterLastBlock = true;
        }
        if (blockMaterial == MAT_WATER && lastBlockId != -2 && (lastBlockFlags & F_ICE) != 0u && !airAfterLastBlock)
        {
            blockId = lastBlockId;
            attrRef = blockId;
            attrs = fetchAttr(attrRef, cfg.waterIndex);
            blockFlags = lastBlockFlags;
            blockMaterial = lastBlockMaterial;
        }
        uint replacedBlockColor = 0u;
        if (replacedWithWater)
        {
            replacedBlockColor = resolveColor(cfg, attrRef, gx, gz, biomeIdx, topY);
            blockId = -1;
            attrRef = -1;
            attrs = fetchAttr(-1, cfg.waterIndex);
            blockFlags = attrs.flags;
            blockMaterial = attrs.materialId;
        }
        bool ignoreBlock = (blockFlags & F_IGNORED) != 0u;
        bool caveBlock = (blockFlags & F_CAVE_IGNORED) != 0u;
        bool drawnAsModel = isDrawnAsModel(cfg, modelsInThisColumn, blockId);
        if (caveBlock || (blockFlags & F_SOLID) == 0u || (blockFlags & F_LIQUID) != 0u || (blockFlags & F_OPAQUE) == 0u || drawnAsModel)
        {
            if (cfg.caveCulling && skyLight == 0 && topY < cfg.caveMaxY && renderDataIndex != 0u && fullIndex != 0u && (fullIndex + 1u) < count)
            {
                int nextSky = int((gIn1[fullIndex + 1u] >> 24) & 0xFu);
                if (nextSky == 0 && getAlpha(lastColor) == 255u && !isDrawnAsModel(cfg, modelsInThisColumn, lastBlockId))
                {
                    uint2 prev = uint2(gRendLo[renderDataIndex - 1u], gRendHi[renderDataIndex - 1u]);
                    prev = setYMin(prev, bottomY);
                    gRendLo[renderDataIndex - 1u] = prev.x;
                    gRendHi[renderDataIndex - 1u] = prev.y;
                }
                continue;
            }
            if (ignoreBlock)
            {
                if (fullIndex == count - 1u)
                {
                    setVoidAir(renderDataIndex, bottomY, blockHeight, uint(skyLight), uint(blockLight));
                }
                continue;
            }
        }
        else if (ignoreBlock)
        {
            skyToApply = skyLight;
            continue;
        }
        drawnAsModel = isDrawnAsModel(cfg, modelsInThisColumn, blockId);
        bool ignoreNonSolidBlock = cfg.ignoreNonColliding
                && (blockFlags & F_SOLID) == 0u
                && (blockFlags & F_LIQUID) == 0u
                && (blockFlags & F_OPAQUE) == 0u
                && !drawnAsModel;
        bool isSnowLayer = (blockFlags & F_SNOW) != 0u && !drawnAsModel;
        bool isWaterSurfaceReplacement = (blockFlags & F_WATER_SURFACE) != 0u && !drawnAsModel;
        if (isSnowLayer || isWaterSurfaceReplacement)
        {
            uint surfaceBlockColor = 0u;
            if (isWaterSurfaceReplacement)
            {
                surfaceBlockColor = resolveColor(cfg, attrRef, gx, gz, biomeIdx, topY);
                blockId = -1;
                attrRef = -1;
                attrs = fetchAttr(-1, cfg.waterIndex);
                blockFlags = attrs.flags;
                blockMaterial = attrs.materialId;
            }
            blockHeight -= 1;
            if (blockHeight == 0)
            {
                ignoreNonSolidBlock = true;
                if (isSnowLayer)
                {
                    uint snowColor = resolveColor(cfg, attrRef, gx, gz, biomeIdx, topY);
                    colorToApply = int(setAlphaFull(snowColor));
                }
                else
                {
                    uint waterColor = resolveColor(cfg, attrRef, gx, gz, biomeIdx, topY);
                    colorToApply = int(tintWaterColor(waterColor, surfaceBlockColor));
                }
            }
        }
        if (ignoreNonSolidBlock)
        {
            uint ignoredColor = resolveColor(cfg, attrRef, gx, gz, biomeIdx, topY);
            uint ignoredAlpha = getAlpha(ignoredColor);
            if (cfg.colorBelowAvoided && !isWaterSurfaceReplacement)
            {
                if (ignoredAlpha != 0u) colorToApply = int(setAlphaFull(ignoredColor));
            }
            if (ignoredAlpha != 0u)
            {
                skyToApply = skyLight;
                blockLightToApply = blockLight;
            }
            if (fullIndex == count - 1u)
            {
                setVoidAir(renderDataIndex, bottomY, blockHeight, uint(skyLight), uint(blockLight));
            }
            continue;
        }
        uint color;
        if (colorToApply == -1)
        {
            int colorBlockId = (drawnAsModel && (blockFlags & F_WATERLOGGED) != 0u) ? -1 : blockId;
            color = resolveColor(cfg, colorBlockId, gx, gz, biomeIdx, topY);
            if (replacedBlockColor != 0u) color = tintWaterColor(color, replacedBlockColor);
            if (skyToApply != -1) { skyLight = skyToApply; skyToApply = -1; }
            if (blockLightToApply != -1) { blockLight = blockLightToApply; blockLightToApply = -1; }
        }
        else
        {
            color = uint(colorToApply);
            colorToApply = -1;
            if (skyToApply != -1) { skyLight = skyToApply; skyToApply = -1; }
            if (blockLightToApply != -1) { blockLight = blockLightToApply; blockLightToApply = -1; }
        }
        if (skyLight == 0 && isDrawnAsModel(cfg, modelsInThisColumn, blockId))
        {
            skyLight = int(getSideSkyLight(cfg, attrRef, gx, gz, topY - 1));
        }
        bool canMerge = blockId == lastBlockId
                || (!isDrawnAsModel(cfg, modelsInThisColumn, blockId) && !isDrawnAsModel(cfg, modelsInThisColumn, lastBlockId));
        if (color == lastColor && bottomY + blockHeight == lastBottom && renderDataIndex > 0u && canMerge)
        {
            uint2 prev = uint2(gRendLo[renderDataIndex - 1u], gRendHi[renderDataIndex - 1u]);
            prev = setYMin(prev, bottomY);
            gRendLo[renderDataIndex - 1u] = prev.x;
            gRendHi[renderDataIndex - 1u] = prev.y;
        }
        else
        {
            isColumnVoid = false;
            uint2 dp = createColorPoint(bottomY + blockHeight, bottomY, color, uint(skyLight), uint(blockLight), blockMaterial);
            gRendLo[renderDataIndex] = dp.x;
            gRendHi[renderDataIndex] = dp.y;
            renderDataIndex++;
        }
        lastBottom = bottomY;
        lastColor = color;
        lastBlockId = blockId;
        lastBlockFlags = blockFlags;
        lastBlockMaterial = blockMaterial;
        airAfterLastBlock = false;
        if (isDrawnAsModel(cfg, modelsInThisColumn, blockId) && !isFaceFull(cfg, blockId, 0u))
        {
            skyToApply = skyLight;
            blockLightToApply = blockLight;
        }
    }
    if (isColumnVoid)
    {
        gRendLo[0] = 0u;
        gRendHi[0] = 0u;
    }
}

//==================//
// reducing list    //
//==================//

uint getLower(uint i) { return gLinkLo[i] & 0xFFFFu; }
uint getHigher(uint i) { return (gLinkLo[i] >> 16) & 0xFFFFu; }
uint getSmaller(uint i) { return gLinkHi[i] & 0xFFFFu; }
uint getBigger(uint i) { return (gLinkHi[i] >> 16) & 0xFFFFu; }
void setLower(uint i, uint v) { gLinkLo[i] = (gLinkLo[i] & 0xFFFF0000u) | (v & 0xFFFFu); }
void setHigher(uint i, uint v) { gLinkLo[i] = (gLinkLo[i] & 0x0000FFFFu) | ((v & 0xFFFFu) << 16); }
void setSmaller(uint i, uint v) { gLinkHi[i] = (gLinkHi[i] & 0xFFFF0000u) | (v & 0xFFFFu); }
void setBigger(uint i, uint v) { gLinkHi[i] = (gLinkHi[i] & 0x0000FFFFu) | ((v & 0xFFFFu) << 16); }
uint2 nodeData(uint i) { return uint2(gNodeLo[i], gNodeHi[i]); }
void setNodeData(uint i, uint2 d) { gNodeLo[i] = d.x; gNodeHi[i] = d.y; }
int nodeMinY(uint i) { return pYMin(nodeData(i)); }
int nodeMaxY(uint i) { return pYMax(nodeData(i)); }
int nodeSize(uint i) { uint2 d = nodeData(i); return pYMax(d) - pYMin(d); }
uint nodeAlphaNibble(uint i) { return pAlphaNibble(nodeData(i)); }
bool nodeVisible(uint i) { return nodeAlphaNibble(i) != 0u; }
bool getModel(uint i) { return (gModelBits[i >> 5] & (1u << (i & 31u))) != 0u; }
void setModelBit(uint i) { gModelBits[i >> 5] |= (1u << (i & 31u)); }
void clearModelBits() { for (uint i = 0u; i < 32u; i++) gModelBits[i] = 0u; }

int cmpInt(int a, int b) { return (a < b) ? -1 : ((a > b) ? 1 : 0); }
int cmpPos(int i, int j, bool bySize)
{
    uint ni = gSort[uint(i)];
    uint nj = gSort[uint(j)];
    if (bySize) return cmpInt(nodeSize(ni), nodeSize(nj));
    return cmpInt(nodeMinY(ni), nodeMinY(nj));
}
void swapSort(int i, int j)
{
    uint t = gSort[uint(i)];
    gSort[uint(i)] = gSort[uint(j)];
    gSort[uint(j)] = t;
}
int med3Sort(int a, int b, int c, bool bySize)
{
    int ab = cmpPos(a, b, bySize);
    int ac = cmpPos(a, c, bySize);
    int bc = cmpPos(b, c, bySize);
    if (ab < 0)
    {
        if (bc < 0) return b;
        return (ac < 0) ? c : a;
    }
    else
    {
        if (bc > 0) return b;
        return (ac > 0) ? c : a;
    }
}
void quickSort(int from, int to, bool bySize)
{
    int stackFrom[64];
    int stackTo[64];
    int sp = 0;
    int curFrom = from;
    int curTo = to;
    for (;;)
    {
        int len = curTo - curFrom;
        if (len > 1)
        {
            if (len < 16)
            {
                for (int i = curFrom; i < curTo; i++)
                {
                    for (int j = i; j > curFrom && cmpPos(j - 1, j, bySize) > 0; j--)
                    {
                        swapSort(j, j - 1);
                    }
                }
            }
            else
            {
                int m = curFrom + len / 2;
                int l = curFrom;
                int n = curTo - 1;
                if (len > 128)
                {
                    int s = len / 8;
                    l = med3Sort(l, l + s, l + 2 * s, bySize);
                    m = med3Sort(m - s, m, m + s, bySize);
                    n = med3Sort(n - 2 * s, n - s, n, bySize);
                }
                m = med3Sort(l, m, n, bySize);
                int a = curFrom;
                int bb = curFrom;
                int c = curTo - 1;
                int d = curTo - 1;
                for (;;)
                {
                    while (bb <= c)
                    {
                        int r = cmpPos(bb, m, bySize);
                        if (r > 0) break;
                        if (r == 0)
                        {
                            if (a == m) m = bb;
                            else if (bb == m) m = a;
                            swapSort(a, bb);
                            a++;
                        }
                        bb++;
                    }
                    while (c >= bb)
                    {
                        int r = cmpPos(c, m, bySize);
                        if (r < 0) break;
                        if (r == 0)
                        {
                            if (d == m) m = c;
                            else if (c == m) m = d;
                            swapSort(c, d);
                            d--;
                        }
                        c--;
                    }
                    if (bb > c) break;
                    if (bb == m) m = c;
                    else if (c == m) m = bb;
                    swapSort(bb, c);
                    bb++;
                    c--;
                }
                int sw = min(a - curFrom, bb - a);
                for (int k = 0; k < sw; k++) swapSort(curFrom + k, bb - sw + k);
                sw = min(d - c, curTo - d - 1);
                for (int k = 0; k < sw; k++) swapSort(bb + k, curTo - sw + k);
                int s1 = bb - a;
                int s2 = d - c;
                if (s2 > 1 && sp < 64)
                {
                    stackFrom[sp] = curTo - s2;
                    stackTo[sp] = curTo;
                    sp++;
                }
                if (s1 > 1 && sp < 64)
                {
                    stackFrom[sp] = curFrom;
                    stackTo[sp] = curFrom + s1;
                    sp++;
                }
            }
        }
        if (sp == 0) break;
        sp--;
        curFrom = stackFrom[sp];
        curTo = stackTo[sp];
    }
}

void removeNode(uint index)
{
    uint lower = getLower(index);
    uint higher = getHigher(index);
    uint smaller = getSmaller(index);
    uint bigger = getBigger(index);
    uint alpha = nodeAlphaNibble(index);
    if (lower != NULL_LINK) setHigher(lower, higher);
    else gLowest = higher;
    if (higher != NULL_LINK) setLower(higher, lower);
    else gHighest = lower;
    if (smaller != NULL_LINK) setBigger(smaller, bigger);
    else gSmallest = bigger;
    if (bigger != NULL_LINK) setSmaller(bigger, smaller);
    else gBiggest = smaller;
    gNodeLo[index] = 0u;
    gNodeHi[index] = 0u;
    gLinkLo[index] = 0xFFFFFFFFu;
    gLinkHi[index] = 0xFFFFFFFFu;
    gSizeWithAir--;
    if (alpha != 0u) gSizeWithoutAir--;
}
void resortSize(uint smaller)
{
    uint bigger = getBigger(smaller);
    if (bigger == NULL_LINK || nodeSize(smaller) <= nodeSize(bigger)) return;
    uint smallest = getSmaller(smaller);
    if (smallest != NULL_LINK) setBigger(smallest, bigger);
    else gSmallest = bigger;
    setSmaller(bigger, smallest);
    do { bigger = getBigger(bigger); } while (bigger != NULL_LINK && nodeSize(smaller) > nodeSize(bigger));
    setSmaller(smaller, bigger != NULL_LINK ? getSmaller(bigger) : gBiggest);
    setBigger(smaller, bigger);
    if (bigger != NULL_LINK) setSmaller(bigger, smaller);
    else gBiggest = smaller;
    smallest = getSmaller(smaller);
    if (smallest != NULL_LINK) setBigger(smallest, smaller);
    else gSmallest = smaller;
}
uint lowerNode(int size)
{
    uint node = gSmallest;
    while (node != NULL_LINK)
    {
        if (nodeSize(node) >= size) return getSmaller(node);
        node = getBigger(node);
    }
    return gBiggest;
}
uint tryMergeStep1(uint current, bool fastPath)
{
    uint result = fastPath ? getSmaller(current) : getBigger(current);
    uint higher = getHigher(current);
    uint lower = getLower(current);
    uint toExtendDownwards;
    uint toRemove;
    bool curModel = getModel(current);
    if (higher != NULL_LINK && !getModel(higher) && nodeAlphaNibble(higher) == nodeAlphaNibble(current))
    {
        if (lower != NULL_LINK && !curModel && nodeAlphaNibble(lower) == nodeAlphaNibble(current))
        {
            if (nodeSize(higher) <= nodeSize(lower))
            {
                toExtendDownwards = higher;
                toRemove = current;
            }
            else
            {
                toExtendDownwards = current;
                toRemove = lower;
            }
        }
        else
        {
            toExtendDownwards = higher;
            toRemove = current;
        }
    }
    else
    {
        if (lower != NULL_LINK && !curModel && nodeAlphaNibble(lower) == nodeAlphaNibble(current))
        {
            toExtendDownwards = current;
            toRemove = lower;
        }
        else
        {
            return result;
        }
    }
    if (result == toRemove) result = getSmaller(result);
    int newMinY = nodeMinY(toRemove);
    setNodeData(toExtendDownwards, setYMin(nodeData(toExtendDownwards), newMinY));
    if (!fastPath) resortSize(toExtendDownwards);
    removeNode(toRemove);
    return fastPath ? result : gSmallest;
}
void sortBySizeAndReLink()
{
    if (gSizeWithAir <= 1u) return;
    uint writeIndex = 0u;
    for (uint readIndex = gLowest; readIndex != NULL_LINK; readIndex = getHigher(readIndex))
    {
        if (gNodeLo[readIndex] != 0u || gNodeHi[readIndex] != 0u)
        {
            gSort[writeIndex] = readIndex;
            writeIndex++;
        }
    }
    quickSort(0, int(writeIndex), true);
    for (uint i = 1u; i < writeIndex; i++)
    {
        uint smaller = gSort[i - 1u];
        uint bigger = gSort[i];
        setSmaller(bigger, smaller);
        setBigger(smaller, bigger);
    }
    if (writeIndex == 0u) writeIndex = 1u;
    gSmallest = gSort[0];
    gBiggest = gSort[writeIndex - 1u];
    setSmaller(gSmallest, NULL_LINK);
    setBigger(gBiggest, NULL_LINK);
}
bool mergeVerySmallConnectedSegments(int target)
{
    for (int specialCase = 1; specialCase <= 2; specialCase++)
    {
        uint current = lowerNode(specialCase + 1);
        while (current != NULL_LINK)
        {
            if (int(gSizeWithoutAir) <= target)
            {
                sortBySizeAndReLink();
                return true;
            }
            current = tryMergeStep1(current, true);
        }
        sortBySizeAndReLink();
    }
    return false;
}
bool mergeConnectedSegments(int target)
{
    uint current = gSmallest;
    while (current != NULL_LINK)
    {
        if (int(gSizeWithoutAir) <= target) return true;
        current = tryMergeStep1(current, false);
    }
    return false;
}
bool removeLeastImportantSegments(int target)
{
    uint center = gSmallest;
    while (center != NULL_LINK)
    {
        if (int(gSizeWithoutAir) <= target) return true;
        uint lower = getLower(center);
        uint higher = getHigher(center);
        if (lower != NULL_LINK && higher != NULL_LINK && nodeAlphaNibble(lower) == nodeAlphaNibble(higher) && !getModel(higher))
        {
            setNodeData(higher, setYMin(nodeData(higher), nodeMinY(lower)));
            resortSize(higher);
            removeNode(lower);
            removeNode(center);
            center = gSmallest;
        }
        else
        {
            center = getBigger(center);
        }
    }
    return false;
}
bool dropModelSegments(int target)
{
    uint node = gLowest;
    while (node != NULL_LINK)
    {
        if (int(gSizeWithoutAir) <= target) return true;
        if (nodeVisible(node) && getModel(node))
        {
            uint2 d = nodeData(node);
            d.y = d.y & ~(0xFu << 24);
            setNodeData(node, d);
            gSizeWithoutAir--;
        }
        node = getHigher(node);
    }
    return false;
}
void forceBottomToMerge(int target)
{
    uint lowest = gLowest;
    while (lowest != NULL_LINK)
    {
        if (int(gSizeWithoutAir) <= target) return;
        int lowY = nodeMinY(lowest);
        uint higher = getHigher(lowest);
        for (;;)
        {
            if (higher == NULL_LINK)
            {
                gLowest = NULL_LINK;
                gHighest = NULL_LINK;
                gSmallest = NULL_LINK;
                gBiggest = NULL_LINK;
                gSizeWithAir = 0u;
                gSizeWithoutAir = 0u;
                return;
            }
            if (nodeVisible(higher))
            {
                setNodeData(higher, setYMin(nodeData(higher), lowY));
                resortSize(higher);
                removeNode(lowest);
                lowest = gLowest;
                break;
            }
            else
            {
                removeNode(lowest);
                lowest = higher;
                higher = getHigher(higher);
            }
        }
    }
}
void copyReducedToRend(int target)
{
    uint writeIndex = 0u;
    for (uint node = gHighest; node != NULL_LINK; node = getLower(node))
    {
        if (nodeVisible(node))
        {
            if (writeIndex < uint(target))
            {
                gRendLo[writeIndex] = gNodeLo[node];
                gRendHi[writeIndex] = gNodeHi[node];
                writeIndex++;
            }
        }
    }
    if (writeIndex == 0u)
    {
        gRendLo[0] = 0u;
        gRendHi[0] = 0u;
        writeIndex = 1u;
    }
    for (uint i = writeIndex; i < uint(target); i++)
    {
        gRendLo[i] = 0u;
        gRendHi[i] = 0u;
    }
}
void runReduction(Cfg cfg, uint count, bool modelsInThisColumn)
{
    clearModelBits();
    uint capacity = (count << 1) - 1u;
    for (uint i = 0u; i < capacity; i++)
    {
        gLinkLo[i] = 0xFFFFFFFFu;
        gLinkHi[i] = 0xFFFFFFFFu;
    }
    uint sizeWithout = 0u;
    for (uint i = 0u; i < count; i++)
    {
        uint2 data = uint2(gRendLo[i], gRendHi[i]);
        if (pVisible(data) && pYMin(data) < pYMax(data))
        {
            gNodeLo[sizeWithout] = data.x;
            gNodeHi[sizeWithout] = data.y;
            if (isModelPred(cfg, modelsInThisColumn, count, data)) setModelBit(sizeWithout);
            gSort[sizeWithout] = sizeWithout;
            sizeWithout++;
        }
    }
    if (sizeWithout == 0u)
    {
        gLowest = NULL_LINK;
        gHighest = NULL_LINK;
        gSmallest = NULL_LINK;
        gBiggest = NULL_LINK;
        gSizeWithAir = 0u;
        gSizeWithoutAir = 0u;
        copyReducedToRend(cfg.maxSlices);
        return;
    }
    quickSort(0, int(sizeWithout), false);
    uint sizeWith = sizeWithout;
    for (uint si = 1u; si < sizeWithout; si++)
    {
        uint lower = gSort[si - 1u];
        uint higher = gSort[si];
        uint2 lowerData = nodeData(lower);
        uint2 higherData = nodeData(higher);
        int lowerMaxY = pYMax(lowerData);
        int higherMinY = pYMin(higherData);
        if (lowerMaxY == higherMinY)
        {
            setHigher(lower, higher);
            setLower(higher, lower);
        }
        else if (lowerMaxY < higherMinY)
        {
            uint2 air = createPoint(0u, 0u, 0u, 0u, higherMinY, lowerMaxY, pSky(higherData), pBlockLight(higherData), pMaterial(higherData));
            gNodeLo[sizeWith] = air.x;
            gNodeHi[sizeWith] = air.y;
            gSort[sizeWith] = sizeWith;
            setLower(higher, sizeWith);
            setHigher(lower, sizeWith);
            setLower(sizeWith, lower);
            setHigher(sizeWith, higher);
            sizeWith++;
        }
        else
        {
            markError();
            gLowest = NULL_LINK;
            gHighest = NULL_LINK;
            gSmallest = NULL_LINK;
            gBiggest = NULL_LINK;
            gSizeWithAir = 0u;
            gSizeWithoutAir = 0u;
            copyReducedToRend(cfg.maxSlices);
            return;
        }
    }
    gLowest = gSort[0];
    gHighest = gSort[sizeWithout - 1u];
    quickSort(0, int(sizeWith), true);
    for (uint si = 1u; si < sizeWith; si++)
    {
        uint smaller = gSort[si - 1u];
        uint bigger = gSort[si];
        setBigger(smaller, bigger);
        setSmaller(bigger, smaller);
    }
    gSmallest = gSort[0];
    gBiggest = gSort[sizeWith - 1u];
    gSizeWithAir = sizeWith;
    gSizeWithoutAir = sizeWithout;
    int target = cfg.maxSlices;
    if (mergeVerySmallConnectedSegments(target)) { copyReducedToRend(target); return; }
    if (mergeConnectedSegments(target)) { copyReducedToRend(target); return; }
    if (removeLeastImportantSegments(target)) { copyReducedToRend(target); return; }
    if (dropModelSegments(target)) { copyReducedToRend(target); return; }
    forceBottomToMerge(target);
    copyReducedToRend(target);
}
void reduceToOne(Cfg cfg, uint count, bool modelsInThisColumn, int target)
{
    uint writeIndex = 0u;
    if (count > 0u)
    {
        uint index = 0u;
        bool found = false;
        uint2 highest;
        uint2 lowest;
        for (; index < count; index++)
        {
            uint2 dp = uint2(gRendLo[index], gRendHi[index]);
            if (pVisible(dp) && !isModelPred(cfg, modelsInThisColumn, count, dp))
            {
                highest = dp;
                lowest = dp;
                found = true;
                break;
            }
        }
        if (found)
        {
            for (; index < count; index++)
            {
                uint2 dp = uint2(gRendLo[index], gRendHi[index]);
                if (pVisible(dp) && !isModelPred(cfg, modelsInThisColumn, count, dp))
                {
                    if (pYMax(dp) > pYMax(highest)) highest = dp;
                    else if (pYMin(dp) < pYMin(lowest)) lowest = dp;
                }
            }
            uint2 result = setYMin(highest, pYMin(lowest));
            gRendLo[0] = result.x;
            gRendHi[0] = result.y;
            writeIndex = 1u;
        }
    }
    if (writeIndex == 0u)
    {
        gRendLo[0] = 0u;
        gRendHi[0] = 0u;
        writeIndex = 1u;
    }
    for (uint i = writeIndex; i < uint(target); i++)
    {
        gRendLo[i] = 0u;
        gRendHi[i] = 0u;
    }
}

//==========================//
// top block attributes pass//
//==========================//

void applyTopBlockData(Cfg cfg, bool modelsInThisColumn, uint count, uint colIdx)
{
    uint ptsBase = POINTS_OFFSET + (colIdx * uint(cfg.maxSlices)) * POINT_WORDS;
    bool active = true;
    for (uint ri = 0u; ri < uint(cfg.maxSlices); ri++)
    {
        uint2 rd = uint2(gRendLo[ri], gRendHi[ri]);
        uint p = ptsBase + ri * POINT_WORDS;
        if (active && (!pExists(rd) || pHasZeroHeight(rd))) active = false;
        if (!active)
        {
            outSet(p + 0u, rd.x);
            outSet(p + 1u, rd.y);
            outSet(p + 2u, 0u);
            outSet(p + 3u, 0u);
            continue;
        }
        int topBlockY = pYMax(rd) - 1;
        uint materialId = pMaterial(rd);
        uint setIdOut = 0u;
        uint blockIdOut = 0u;
        uint fluidAmount = (materialId == MAT_WATER || materialId == MAT_LAVA) ? 8u : 0u;
        bool waterlogged = false;
        for (uint fi = 0u; fi < count; fi++)
        {
            uint w1 = gIn1[fi];
            int bottomY = int((w1 >> 12) & 0xFFFu);
            if (bottomY > topBlockY) continue;
            int blockHeight = int(w1 & 0xFFFu);
            if (topBlockY < bottomY + blockHeight)
            {
                int block = int(gIn0[fi] & 0xFFFFu);
                Attr attrs = fetchAttr(block, cfg.waterIndex);
                uint blockMaterial = attrs.materialId;
                if (materialId == MAT_SNOW && blockMaterial != materialId && fi > 0u)
                {
                    int aboveIdx = int(gIn0[fi - 1u] & 0xFFFFu);
                    Attr above = fetchAttr(aboveIdx, cfg.waterIndex);
                    if ((above.flags & F_AIR) == 0u)
                    {
                        block = aboveIdx;
                        attrs = above;
                        blockMaterial = above.materialId;
                    }
                }
                bool rww = isReplacedWithWater(cfg, modelsInThisColumn, fi, count);
                int blockCacheId = block;
                if (rww)
                {
                    blockCacheId = -1;
                    attrs = fetchAttr(-1, cfg.waterIndex);
                }
                if (cfg.hasSetIds) setIdOut = attrs.setId;
                blockIdOut = attrs.blockId;
                uint blockFluidAmount = (blockCacheId >= 0) ? attrs.fluidAmount : fetchAttr(-1, cfg.waterIndex).fluidAmount;
                if (blockFluidAmount != 0u) fluidAmount = blockFluidAmount;
                waterlogged = (attrs.flags & F_WATERLOGGED) != 0u && !isDrawnAsModel(cfg, modelsInThisColumn, blockCacheId);
            }
            break;
        }
        outSet(p + 0u, rd.x);
        outSet(p + 1u, rd.y);
        outSet(p + 2u, blockIdOut);
        outSet(p + 3u, (setIdOut & 0xFFFFu) | ((fluidAmount & 0xFu) << 16) | (waterlogged ? (1u << 20) : 0u));
    }
}

//======//
// main //
//======//

[shader("compute")]
[numthreads(1, 1, 1)]
void main(uint3 tid : SV_DispatchThreadID)
{
    uint gx = tid.x;
    uint gz = tid.y;
    uint colIdx = gx + gz * WIDTH;
    Cfg cfg;
    cfg.detail = int(param(P_DETAIL));
    cfg.sectionX = int(param(P_SECTION_X));
    cfg.sectionZ = int(param(P_SECTION_Z));
    cfg.minY = int(param(P_MIN_Y));
    cfg.height = int(param(P_HEIGHT));
    cfg.maxSlices = int(param(P_MAX_SLICES));
    cfg.biomeCount = param(P_BIOME_COUNT);
    cfg.waterIndex = param(P_BLOCK_REF_COUNT);
    cfg.radius = int(param(P_RADIUS));
    cfg.caveMaxY = int(param(P_CAVE_CULL_MAX_Y));
    uint cfgFlags = param(P_FLAGS);
    cfg.caveCulling = (cfgFlags & CFG_CAVE_CULLING) != 0u;
    cfg.ignoreNonColliding = (cfgFlags & CFG_IGNORE_NON_COLLIDING) != 0u;
    cfg.colorBelowAvoided = (cfgFlags & CFG_COLOR_BELOW_AVOIDED) != 0u;
    cfg.modelsDrawn = (cfgFlags & CFG_MODELS_DRAWN) != 0u;
    cfg.hasSetIds = (cfgFlags & CFG_HAS_SET_IDS) != 0u;
    cfg.usesTextures = (cfgFlags & CFG_USES_TEXTURES) != 0u;

    gError = 0u;
    uint sectionFlags = secGet(SEC_H_FLAGS);
    if (gx == 0u && gz == 0u)
    {
        uint headerFlags = 0u;
        if ((sectionFlags & 1u) != 0u) headerFlags |= GRS_FLAG_EMPTY;
        if (cfg.hasSetIds) headerFlags |= GRS_FLAG_HAS_SET_IDS;
        if (cfg.usesTextures) headerFlags |= GRS_FLAG_USES_TEXTURES;
        if (cfg.modelsDrawn) headerFlags |= GRS_FLAG_MODELS_DRAWN;
        outSet(0u, GRS_MAGIC);
        outSet(1u, GRS_VERSION);
        outSet(2u, headerFlags);
        outSet(3u, uint(cfg.detail));
        outSet(4u, uint(cfg.sectionX));
        outSet(5u, uint(cfg.sectionZ));
        outSet(6u, uint(cfg.minY));
        outSet(7u, uint(cfg.height));
        outSet(8u, WIDTH);
        outSet(9u, GRID_COLUMNS);
        outSet(10u, uint(cfg.maxSlices));
        outSet(11u, POINTS_OFFSET + GRID_COLUMNS * uint(cfg.maxSlices) * POINT_WORDS);
        outSet(12u, COLUMN_TABLE_OFFSET);
        outSet(13u, POINTS_OFFSET);
    }
    if ((sectionFlags & 1u) != 0u) return;

    bool isCenter = (gx >= 1u && gx <= 64u && gz >= 1u && gz <= 64u);
    uint neighborIdx = 8u;
    if (!isCenter)
    {
        if (gz >= 1u && gz <= 64u && gx == 0u) neighborIdx = 0u;
        else if (gz >= 1u && gz <= 64u && gx == 65u) neighborIdx = 1u;
        else if (gx >= 1u && gx <= 64u && gz == 0u) neighborIdx = 2u;
        else if (gx >= 1u && gx <= 64u && gz == 65u) neighborIdx = 3u;
        else if (gx == 0u && gz == 0u) neighborIdx = 4u;
        else if (gx == 65u && gz == 0u) neighborIdx = 5u;
        else if (gx == 0u && gz == 65u) neighborIdx = 6u;
        else neighborIdx = 7u;
    }
    uint neighborMask = param(P_NEIGHBOR_MASK);
    bool present = isCenter || (neighborIdx < 8u && ((neighborMask >> neighborIdx) & 1u) != 0u);
    if (!present) return;

    uint entry = sectionColumnTable() + colIdx * 2u;
    uint start = secGet(entry);
    uint columnWord1 = secGet(entry + 1u);
    uint count = columnWord1 & 0xFFFFu;
    uint genStep = (columnWord1 >> 16) & 0xFFu;
    bool modelsInThisColumn = cfg.modelsDrawn && genStep >= 8u;
    uint cbase = COLUMN_TABLE_OFFSET + colIdx * COLUMN_TABLE_WORDS;
    if (count > MAX_POINTS)
    {
        gError = 1u;
        outSet(cbase + 2u, COLUMN_FLAG_PRESENT | (modelsInThisColumn ? COLUMN_FLAG_MODELS : 0u));
        outSet(cbase + 3u, gError);
        return;
    }
    if (count == 0u)
    {
        uint ptsBase = POINTS_OFFSET + colIdx * uint(cfg.maxSlices) * POINT_WORDS;
        for (uint i = 0u; i < uint(cfg.maxSlices) * POINT_WORDS; i++) outSet(ptsBase + i, 0u);
        outSet(cbase + 0u, 0u);
        outSet(cbase + 1u, 0u);
        outSet(cbase + 2u, COLUMN_FLAG_PRESENT | (modelsInThisColumn ? COLUMN_FLAG_MODELS : 0u));
        outSet(cbase + 3u, 0u);
        return;
    }
    for (uint i = 0u; i < count; i++)
    {
        gIn0[i] = secGet(start + i * 2u);
        gIn1[i] = secGet(start + i * 2u + 1u);
    }
    uint zeroCount = count > uint(cfg.maxSlices) ? count : uint(cfg.maxSlices);
    for (uint i = 0u; i < zeroCount; i++)
    {
        gRendLo[i] = 0u;
        gRendHi[i] = 0u;
    }
    gVoidLo = 0u;
    gVoidHi = 0u;
    transformColumn(cfg, gx, gz, isCenter, modelsInThisColumn, count);
    if (count > uint(cfg.maxSlices))
    {
        if (cfg.maxSlices <= 1) reduceToOne(cfg, count, modelsInThisColumn, cfg.maxSlices);
        else runReduction(cfg, count, modelsInThisColumn);
    }
    applyTopBlockData(cfg, modelsInThisColumn, count, colIdx);
    outSet(cbase + 0u, gVoidLo);
    outSet(cbase + 1u, gVoidHi);
    outSet(cbase + 2u, COLUMN_FLAG_PRESENT | (modelsInThisColumn ? COLUMN_FLAG_MODELS : 0u));
    outSet(cbase + 3u, gError);
}
