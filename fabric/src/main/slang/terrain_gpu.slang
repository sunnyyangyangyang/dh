#include "dh_gpu_decode.slangh"
#include "dh_terrain_common.slangh"

// GPU-driven terrain vertex/fragment path (Vulkan indexed indirect draw).
// Varying budget: 52B/vertex (position 16 + color 16 + vPosOrUv 12 + viewDist 4 + packed ids 4).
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

// fraction of their distance flat models are pulled toward the camera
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

[shader("vertex")]
TerrainVarying vertMain(uint vertexId : SV_VertexID, uint itemIndex : SV_StartInstanceLocation)
{
    DescriptorHandle<StructuredBuffer<DrawItem>> items = (DescriptorHandle<StructuredBuffer<DrawItem>>)root.items;
    DrawItem item = (*items)[itemIndex];
    int3 modelOffset = item.modelOffsetSlot.xyz;
    int recordSlot = item.modelOffsetSlot.w;
    DhVertex vertex = dh_decodeVertex(vertexId, recordSlot);
    float3 vPosition = vertex.position;
    uint meta = vertex.meta;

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

    uint lights = meta & 0xFFu;
    float skyLight = float(lights >> 4u) * (1.0 / 16.0) + (0.5 / 16.0);
    float blockLight = float(lights & 15u) * (1.0 / 16.0) + (0.5 / 16.0);
    DescriptorHandle<Texture2D<float4>> lightMap = (DescriptorHandle<Texture2D<float4>>)root.lightMapImage;
    DescriptorHandle<SamplerState> lightMapSampler = (DescriptorHandle<SamplerState>)root.lightMapSampler;
    float4 lightMapColor = (*lightMap).SampleLevel((*lightMapSampler), float2(skyLight, blockLight), 0.0);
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

    o.vViewDist = length(vertexWorldPos);
    o.position = position;
    o.vertexColor = vertexColor;
    return o;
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
