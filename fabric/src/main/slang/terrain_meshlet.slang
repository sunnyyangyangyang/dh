#include "dh_gpu_decode.slangh"
#include "dh_terrain_common.slangh"

// Mesh-shader terrain path (VK_EXT_mesh_shader): replaces the vertex/index pull with
// one thread per quad in a 32-quad workgroup (128 output vertices / 64 triangles).
// The indirect draw command carries the DrawItem index in its 4th word (see dh_cull.slangh).
struct TerrainVarying
{
    float4 position : SV_Position;
    [[vk::location(0)]] float4 vertexColor;
    [[vk::location(1)]] float3 vertexWorldPos;
    [[vk::location(2)]] float3 vBlockPos;
    // bits 0..2 normal index, 3..18 texture tile id, 19 model-uv flag; packing cuts mesh output bandwidth
    [[vk::location(3)]] nointerpolation uint vPackedIds;
    [[vk::location(4)]] float2 vModelUv;
};

static const float FLAT_MODEL_PULL = 0.001;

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

TerrainVarying computeTerrainVertex(DhVertex vertex, int3 modelOffset, float4 lightMapColor)
{
    float3 vPosition = vertex.position;
    uint meta = vertex.meta;

    TerrainVarying o;
    o.vBlockPos = vPosition;
    o.vPackedIds = (vertex.normalIndex & 7u) | ((vertex.textureTileId & 0xFFFFu) << 3u)
            | (((vertex.flags & DH_MODEL_UV_FLAG) != 0u ? 1u : 0u) << 19u);
    o.vModelUv = vertex.modelUv;

    int3 relOffset = modelOffset - root.vertShared.uCorseCameraPos;
    float3 vertexWorldPos = vPosition + (float3(relOffset) - root.vertShared.uFineCameraPos);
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

    float4 vertexColor = float4(lightMapColor.xyz, 1.0);
    if (root.vertShared.uIsWhiteWorld == 0)
    {
        vertexColor *= vertex.color;
    }

    // keeps flat models from z-fighting with the block behind them
    if ((vertex.flags & DH_FLAT_NEAR_SIDE_FLAG) != 0u)
    {
        vertexWorldPos *= 1.0 - FLAT_MODEL_PULL;
    }

    float4 position = mul(root.vertShared.uCombinedMatrix, float4(vertexWorldPos, 1.0));
    if (root.vertShared.uFrameMod8 >= 0.0)
    {
        position.xy = TAAJitter(position.xy, position.w);
    }

    o.vertexWorldPos = vertexWorldPos;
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
    SetMeshOutputCounts(remaining * 4u, remaining * 2u);
    uint lane = groupThreadId.x;
    if (lane >= remaining) return;
    uint quad = groupBase + lane;
    uint baseVertex = lane * 4u;
    // All four corners share one record and one lightmap sample: read them once per quad.
    uint4 firstWords;
    uint4 lastWords;
    dh_readRecordSelect(recordSlot, int(quad), firstWords, lastWords);
    float4 lightMapColor = dh_sampleLightMap(lastWords.w & 0xFFu);
    for (uint c = 0u; c < 4u; c++)
    {
        DhVertex vertex = dh_decodeVertexFromRecord(c, firstWords, lastWords);
        verts[baseVertex + c] = computeTerrainVertex(vertex, modelOffset, lightMapColor);
    }
    uint base = lane * 4u;
    tris[lane * 2u + 0u] = uint3(base, base + 1u, base + 2u);
    tris[lane * 2u + 1u] = uint3(base + 2u, base + 3u, base);
}

[shader("fragment")]
float4 fragMain(TerrainVarying input) : SV_Target
{
    uint textureTileId = (input.vPackedIds >> 3u) & 0xFFFFu;
    uint usesModelUv = (input.vPackedIds >> 19u) & 1u;
    uint normalIndex = input.vPackedIds & 7u;
    float viewDist = length(input.vertexWorldPos);
    float2 uvRaw = (usesModelUv != 0u) ? input.vModelUv : blockFaceUv(input.vBlockPos, normalIndex);
    return terrainFrag(input.vertexColor, input.position.xy, textureTileId, usesModelUv, normalIndex,
            uvRaw, input.vBlockPos, viewDist);
}
