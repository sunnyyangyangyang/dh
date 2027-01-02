#include "dh_gpu_decode.slangh"
#include "dh_terrain_common.slangh"

// Mesh-shader terrain path (VK_EXT_mesh_shader): replaces the vertex/index pull with
// one thread per quad in a 32-quad workgroup (128 output vertices / 64 triangles).
// Per-quad clip-space/sub-pixel culling compacts surviving quads with wave prefix counts.
// The indirect draw command carries the DrawItem index in its 4th word (see dh_cull.slangh).
struct TerrainVarying
{
    float4 position : SV_Position;
    [[vk::location(0)]] float4 vertexColor;
    // Texel-projected face UV when textureTileId != 0, block-local position when textureTileId == 0
    // (the two uses are mutually exclusive in fragMain, so one float3 serves both).
    [[vk::location(1)]] float3 vPosOrUv;
    [[vk::location(2)]] float vViewDist;
    // bits 0..2 normal index, 3..18 texture tile id, 19 model-uv flag
    [[vk::location(3)]] nointerpolation uint vPackedIds;
};

static const float FLAT_MODEL_PULL = 0.001;

// Subgroup-size agnostic workgroup compaction state (no Wave intrinsics needed).
groupshared uint gMeshKeep[32];
groupshared uint gMeshOffset[32];
groupshared uint gMeshKeepCount;

static const float2 jitterOffsets[8] =
{
    float2(0.125, -0.375),
    float2(-0.125, 0.375),
    float2(0.625, 0.125),
    float2(0.375, -0.625),
    float2(-0.625, 0.625),
    float2(-0.875, -0.125),
    float2(0.375, -0.875),
    float2(0.875, 0.875)
};

float2 TAAJitter(float2 coord, float w)
{
    float2 offset = jitterOffsets[int(root.vertShared.uFrameMod8)] * (w * float2(root.vertShared.uInvViewWidth, root.vertShared.uInvViewHeight));
    return coord + offset;
}

void computeTerrainPosition(DhVertex vertex, int3 modelOffset, out float3 vertexWorldPos, out float4 position)
{
    float3 vPosition = vertex.position;
    uint meta = vertex.meta;

    int3 relOffset = modelOffset - root.vertShared.uCorseCameraPos;
    vertexWorldPos = vPosition + (float3(relOffset) - root.vertShared.uFineCameraPos);
    float vertexYPos = vPosition.y + root.vertShared.uWorldYOffset;

    uint mirco = (meta & 0xFF00u) >> 8u;
    float mx = (mirco & 1u) != 0u ? root.vertShared.uMircoOffset : 0.0;
    mx = (mirco & 2u) != 0u ? -mx : mx;
    float mz = (mirco & 16u) != 0u ? root.vertShared.uMircoOffset : 0.0;
    mz = (mirco & 32u) != 0u ? -mz : mz;
    vertexWorldPos.x += mx;
    vertexWorldPos.z += mz;

    // apply the earth curvature if needed
    if (root.vertShared.uEarthRadius < -1.0 || root.vertShared.uEarthRadius > 1.0)
    {
        float localRadius = root.vertShared.uEarthRadius + vertexYPos;
        float phi = length(vertexWorldPos.xz) / localRadius;
        if (phi > 1e-6)
        {
            vertexWorldPos.y += (cos(phi) - 1.0) * localRadius;
            vertexWorldPos.xz = vertexWorldPos.xz * sin(phi) / phi;
        }
    }

    // keeps flat models from z-fighting with the block behind them
    if ((vertex.flags & DH_FLAT_NEAR_SIDE_FLAG) != 0u)
    {
        vertexWorldPos *= 1.0 - FLAT_MODEL_PULL;
    }

    position = mul(root.vertShared.uCombinedMatrix, float4(vertexWorldPos, 1.0));
    if (root.vertShared.uFrameMod8 >= 0.0)
    {
        position.xy = TAAJitter(position.xy, position.w);
    }
}

TerrainVarying computeTerrainVertex(DhVertex vertex, int3 modelOffset, float4 lightMapColor)
{
    float3 vPosition = vertex.position;

    TerrainVarying o;
    o.vPackedIds = (vertex.normalIndex & 7u) | ((vertex.textureTileId & 0xFFFFu) << 3u)
            | (((vertex.flags & DH_MODEL_UV_FLAG) != 0u ? 1u : 0u) << 19u);
    if (vertex.textureTileId != 0u)
    {
        float2 uv = ((vertex.flags & DH_MODEL_UV_FLAG) != 0u)
                ? vertex.modelUv : blockFaceUv(vertex.position, vertex.normalIndex);
        o.vPosOrUv = float3(uv, 0.0);
    }
    else
    {
        o.vPosOrUv = vPosition;
    }

    float3 vertexWorldPos;
    float4 position;
    computeTerrainPosition(vertex, modelOffset, vertexWorldPos, position);

    float4 vertexColor = float4(lightMapColor.xyz, 1.0);
    if (root.vertShared.uIsWhiteWorld == 0)
    {
        vertexColor *= vertex.color;
    }

    o.vViewDist = length(vertexWorldPos);
    o.position = position;
    o.vertexColor = vertexColor;
    return o;
}

[shader("mesh")]
[numthreads(32, 1, 1)]
[outputtopology("triangle")]
void meshMain(uint3 groupId : SV_GroupID, uint3 groupThreadId : SV_GroupThreadID, uint drawId : SV_DrawIndex,
        out vertices TerrainVarying verts[128], out indices uint3 tris[64])
{
    DescriptorHandle<StructuredBuffer<uint>> meshIndirect =
        (DescriptorHandle<StructuredBuffer<uint>>)root.meshIndirect;
    uint entry = (root.meshItemBase + drawId) * 5u;
    uint itemIndex = (*meshIndirect)[entry + 3u];
    DescriptorHandle<StructuredBuffer<DrawItem>> items = (DescriptorHandle<StructuredBuffer<DrawItem>>)root.items;
    DrawItem item = (*items)[itemIndex];
    int recordSlot = item.modelOffsetSlot.w;
    int3 modelOffset = item.modelOffsetSlot.xyz;
    uint quadCount = uint(item.minIndexCount.w) / 6u;
    uint groupBase = groupId.x * 32u;
    uint remaining = quadCount > groupBase ? min(32u, quadCount - groupBase) : 0u;
    uint lane = groupThreadId.x;
    uint quad = groupBase + lane;
    bool keep = lane < remaining;
    uint4 firstWords = uint4(0u, 0u, 0u, 0u);
    uint4 lastWords = uint4(0u, 0u, 0u, 0u);
    float4 clipPos[4];
    if (keep)
    {
        dh_readRecordSelect(recordSlot, int(quad), firstWords, lastWords);
        [unroll]
        for (uint c = 0u; c < 4u; c++)
        {
            DhVertex vertex = dh_decodeVertexFromRecord(c, firstWords, lastWords);
            float3 vertexWorldPos;
            computeTerrainPosition(vertex, modelOffset, vertexWorldPos, clipPos[c]);
        }
        // Conservative per-quad visibility: keep any quad that crosses the camera/near
        // plane, or whose screen bbox contains a pixel center inside the viewport.
        bool anyBehind = false;
        float2 ndcMin = float2(1e30, 1e30);
        float2 ndcMax = float2(-1e30, -1e30);
        [unroll]
        for (uint c = 0u; c < 4u; c++)
        {
            float4 clip = clipPos[c];
            if (!(clip.w > 1e-5) || !(clip.x == clip.x) || !(clip.y == clip.y) || !(clip.z == clip.z))
            {
                anyBehind = true;
            }
            else
            {
                float3 ndc = clip.xyz / clip.w;
                ndcMin = min(ndcMin, ndc.xy);
                ndcMax = max(ndcMax, ndc.xy);
            }
        }
        if (!anyBehind)
        {
            bool outsideFrustum = ndcMax.x < -1.0 || ndcMin.x > 1.0
                    || ndcMax.y < -1.0 || ndcMin.y > 1.0;
            if (!outsideFrustum)
            {
                float2 viewSize = 1.0 / float2(root.vertShared.uInvViewWidth, root.vertShared.uInvViewHeight);
                float2 pxMin = (ndcMin * 0.5 + 0.5) * viewSize;
                float2 pxMax = (ndcMax * 0.5 + 0.5) * viewSize;
                bool outsideView = pxMax.x < 0.0 || pxMax.y < 0.0
                        || pxMin.x > viewSize.x || pxMin.y > viewSize.y;
                float2 expandedMin = max(pxMin, float2(0.0, 0.0)) - 0.01;
                float2 expandedMax = min(pxMax, viewSize) + 0.01;
                float2 firstCenter = ceil(expandedMin - 0.5);
                float2 lastCenter = floor(expandedMax - 0.5);
                bool noPixelCenter = firstCenter.x > lastCenter.x || firstCenter.y > lastCenter.y;
                keep = !outsideView && !noPixelCenter;
            }
            else
            {
                keep = false;
            }
        }
    }
    gMeshKeep[lane] = keep ? 1u : 0u;
    GroupMemoryBarrierWithGroupSync();
    if (lane == 0u)
    {
        uint sum = 0u;
        [unroll]
        for (uint i = 0u; i < 32u; i++)
        {
            gMeshOffset[i] = sum;
            sum += gMeshKeep[i];
        }
        gMeshKeepCount = sum;
    }
    GroupMemoryBarrierWithGroupSync();
    uint keepCount = gMeshKeepCount;
    uint outSlot = gMeshOffset[lane];
    if (root.meshStatsEnabled != 0u && lane == 0u && keepCount < remaining)
    {
        DescriptorHandle<RWStructuredBuffer<uint>> meshStats =
            (DescriptorHandle<RWStructuredBuffer<uint>>)root.meshStats;
        InterlockedAdd((*meshStats)[27u], remaining - keepCount);
    }
    SetMeshOutputCounts(keepCount * 4u, keepCount * 2u);
    if (!keep) return;
    float4 lightMapColor = dh_sampleLightMap(lastWords.w & 0xFFu);
    uint base = outSlot * 4u;
    [unroll]
    for (uint c = 0u; c < 4u; c++)
    {
        DhVertex vertex = dh_decodeVertexFromRecord(c, firstWords, lastWords);
        verts[base + c] = computeTerrainVertex(vertex, modelOffset, lightMapColor);
    }
    tris[outSlot * 2u + 0u] = uint3(base, base + 1u, base + 2u);
    tris[outSlot * 2u + 1u] = uint3(base + 2u, base + 3u, base);
}

[shader("fragment")]
float4 fragMain(TerrainVarying input) : SV_Target
{
    uint textureTileId = (input.vPackedIds >> 3u) & 0xFFFFu;
    uint usesModelUv = (input.vPackedIds >> 19u) & 1u;
    uint normalIndex = input.vPackedIds & 7u;
    return terrainFrag(input.vertexColor, input.position.xy, textureTileId, usesModelUv, normalIndex,
            input.vPosOrUv.xy, input.vPosOrUv, input.vViewDist);
}
