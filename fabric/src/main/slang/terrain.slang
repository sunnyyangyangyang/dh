#include "dh_terrain.slangh"
#include "dh_terrain_common.slangh"

// Cross-stage ABI: same locations/qualifiers as DH's terrain/blaze shaders.
struct TerrainVarying
{
    float4 position : SV_Position;
    [[vk::location(1)]] float4 vertexColor;
    [[vk::location(2)]] float3 vertexWorldPos;
    [[vk::location(3)]] float3 vBlockPos;
    [[vk::location(4)]] nointerpolation uint vNormalIndex;
    [[vk::location(5)]] nointerpolation uint vTextureTileId;
    [[vk::location(7)]] float2 vModelUv;
    [[vk::location(8)]] nointerpolation uint vUsesModelUv;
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
TerrainVarying vertMain(uint vertexId : SV_VertexID)
{
    DhVertex vertex = dh_decodeVertex(vertexId);
    float3 vPosition = vertex.position;
    uint meta = vertex.meta;

    TerrainVarying o;
    o.vBlockPos = vPosition;
    o.vNormalIndex = vertex.normalIndex;
    o.vTextureTileId = vertex.textureTileId;
    o.vModelUv = vertex.modelUv;
    o.vUsesModelUv = vertex.flags & DH_MODEL_UV_FLAG;

    int3 relOffset = root.modelOffset.xyz - root.vertShared.uCorseCameraPos;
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

    o.vertexWorldPos = vertexWorldPos;
    o.position = position;
    o.vertexColor = vertexColor;
    return o;
}

[shader("fragment")]
float4 fragMain(TerrainVarying input) : SV_Target
{
    uint usesModelUv = input.vUsesModelUv != 0u ? 1u : 0u;
    float2 uvRaw = (usesModelUv != 0u) ? input.vModelUv : blockFaceUv(input.vBlockPos, input.vNormalIndex);
    float viewDist = length(input.vertexWorldPos);
    return terrainFrag(input.vertexColor, input.position.xy, input.vTextureTileId, usesModelUv, input.vNormalIndex,
            uvRaw, input.vBlockPos, viewDist);
}
