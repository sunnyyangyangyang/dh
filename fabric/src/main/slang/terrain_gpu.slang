#include "dh_gpu_decode.slangh"

[[vk::binding(0, 0)]] ConstantBuffer<VertSharedUniformBlock> vertShared;
[[vk::binding(1, 0)]] ConstantBuffer<FragUniformBlock> fragUniform;
[[vk::binding(2, 0)]] Sampler2D uLightMap;
[[vk::binding(3, 0)]] Sampler2D uBlockAtlas;
[[vk::binding(6, 0)]] StructuredBuffer<DrawItem> uItems;

// Cross-stage ABI: same locations/qualifiers as DH's terrain/blaze shaders.
struct TerrainVarying
{
    float4 position : SV_Position;
    [[vk::location(0)]] float3 vPos;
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
    float2 offset = jitterOffsets[int(vertShared.uFrameMod8)] * (w / float2(vertShared.uViewWidth, vertShared.uViewHeight));
    return coord + offset;
}

[shader("vertex")]
TerrainVarying vertMain(uint vertexId : SV_VertexID, uint itemIndex : SV_StartInstanceLocation)
{
    DrawItem item = uItems[itemIndex];
    int3 modelOffset = item.modelOffsetSlot.xyz;
    int recordSlot = item.modelOffsetSlot.w;
    DhVertex vertex = dh_decodeVertex(vertexId, recordSlot);
    float3 vPosition = vertex.position;
    uint meta = vertex.meta;

    TerrainVarying o;
    o.vPos = vPosition;
    o.vBlockPos = vPosition;
    o.vNormalIndex = vertex.normalIndex;
    o.vTextureTileId = vertex.textureTileId;
    o.vModelUv = vertex.modelUv;
    o.vUsesModelUv = vertex.flags & DH_MODEL_UV_FLAG;

    int3 relOffset = modelOffset - vertShared.uCorseCameraPos;
    float3 vertexWorldPos = vPosition + (float3(relOffset) - vertShared.uFineCameraPos);
    float vertexYPos = vPosition.y + vertShared.uWorldYOffset;

    uint mirco = (meta & 0xFF00u) >> 8u;
    float mx = (mirco & 1u) != 0u ? vertShared.uMircoOffset : 0.0;
    mx = (mirco & 2u) != 0u ? -mx : mx;
    float mz = (mirco & 16u) != 0u ? vertShared.uMircoOffset : 0.0;
    mz = (mirco & 32u) != 0u ? -mz : mz;
    vertexWorldPos.x += mx;
    vertexWorldPos.z += mz;

    // apply the earth curvature if needed
    if (vertShared.uEarthRadius < -1.0 || vertShared.uEarthRadius > 1.0)
    {
        float localRadius = vertShared.uEarthRadius + vertexYPos;
        float phi = length(vertexWorldPos.xz) / localRadius;
        vertexWorldPos.y += (cos(phi) - 1.0) * localRadius;
        vertexWorldPos.xz = vertexWorldPos.xz * sin(phi) / phi;
    }

    uint lights = meta & 0xFFu;
    float skyLight = (float(lights / 16u) + 0.5) / 16.0;
    float blockLight = (fmod(float(lights), 16.0) + 0.5) / 16.0;
    float4 lightMapColor = uLightMap.SampleLevel(float2(skyLight, blockLight), 0.0);
    float4 vertexColor = float4(lightMapColor.xyz, 1.0);
    if (vertShared.uIsWhiteWorld == 0)
    {
        vertexColor *= vertex.color;
    }

    // keeps flat models from z-fighting with the block behind them
    if ((vertex.flags & DH_FLAT_NEAR_SIDE_FLAG) != 0u)
    {
        vertexWorldPos *= 1.0 - FLAT_MODEL_PULL;
    }

    float4 position = mul(vertShared.uCombinedMatrix, float4(vertexWorldPos, 1.0));
    if (vertShared.uFrameMod8 >= 0.0)
    {
        position.xy = TAAJitter(position.xy, position.w);
    }

    o.vertexWorldPos = vertexWorldPos;
    o.position = position;
    o.vertexColor = vertexColor;
    return o;
}

// The random functions for different dimensions
float rand(float co) { return frac(sin(co * (91.3458)) * 47453.5453); }
float rand(float2 co) { return frac(sin(dot(co.xy, float2(12.9898, 78.233))) * 43758.5453); }
float rand(float3 co) { return rand(co.xy + rand(co.z)); }

float3 quantizeColor(float3 val, int stepSize)
{
    float s = float(stepSize);
    return floor(val * s) / s;
}

void applyNoise(inout float4 fragColor, float3 vPos, float viewDist)
{
    float3 vertexNormal = normalize(cross(ddy(vPos.xyz), ddx(vPos.xyz)));
    float3 fixedVPos = vPos.xyz + vertexNormal * 0.001;

    float noiseAmplification = fragUniform.uNoiseIntensity;
    float lum = (fragColor.r + fragColor.g + fragColor.b) / 3.0;
    noiseAmplification = (1.0 - pow(lum * 2.0 - 1.0, 2.0)) * noiseAmplification;
    noiseAmplification *= fragColor.a;

    float randomValue = rand(quantizeColor(fixedVPos, fragUniform.uNoiseSteps)) * 2.0 * noiseAmplification - noiseAmplification;

    float3 newCol = fragColor.rgb + (1.0 - fragColor.rgb) * randomValue;
    newCol = clamp(newCol, 0.0, 1.0);

    if (fragUniform.uNoiseDropoff != 0)
    {
        float distF = min(viewDist / float(fragUniform.uNoiseDropoff), 1.0);
        newCol = lerp(newCol, fragColor.rgb, distF);
    }

    fragColor.rgb = newCol;
}

static const float bayer4x4[16] =
{
    0.0,  8.0,  2.0, 10.0,
    12.0, 4.0, 14.0,  6.0,
    3.0, 11.0,  1.0,  9.0,
    15.0, 7.0, 13.0,  5.0
};

float bayerMatrix4x4(float2 st)
{
    int x = int(fmod(st.x, 4.0));
    int y = int(fmod(st.y, 4.0));
    int index = y * 4 + x;
    return bayer4x4[index] / 16.0;
}

// The normal index order is EDhDirection: 0 down, 1 up, 2 north, 3 south, 4 west, 5 east
float2 blockFaceUv(TerrainVarying input)
{
    float3 pos = input.vBlockPos;
    if (input.vNormalIndex == 0u) return float2(pos.x, 1.0 - pos.z); // down
    if (input.vNormalIndex == 1u) return float2(pos.x, pos.z); // up
    if (input.vNormalIndex == 2u) return float2(1.0 - pos.x, 1.0 - pos.y); // north
    if (input.vNormalIndex == 3u) return float2(pos.x, 1.0 - pos.y); // south
    if (input.vNormalIndex == 4u) return float2(pos.z, 1.0 - pos.y); // west
    return float2(1.0 - pos.z, 1.0 - pos.y); // east
}

[shader("fragment")]
float4 fragMain(TerrainVarying input) : SV_Target
{
    float4 fragColor = input.vertexColor;

    if (input.vTextureTileId != 0u)
    {
        uint atlasWidth;
        uint atlasHeight;
        uBlockAtlas.GetDimensions(atlasWidth, atlasHeight);
        float2 atlasSize = float2(float(atlasWidth), float(atlasHeight));
        float2 tileOrigin = float2(float(input.vTextureTileId % 256u), float(input.vTextureTileId / 256u)) * 16.0;
        float2 faceUv = (input.vUsesModelUv != 0u) ? min(input.vModelUv, float2(0.999, 0.999)) : blockFaceUv(input);
        float2 tileScale = 16.0 / atlasSize;
        float2 uv = tileOrigin / atlasSize + frac(faceUv) * tileScale;
        float4 tile = uBlockAtlas.SampleGrad(uv, ddx(faceUv) * tileScale, ddy(faceUv) * tileScale);

        // clear pixels in model textures are cut out
        if (input.vUsesModelUv != 0u
            && uBlockAtlas.Load(int3(int2(tileOrigin + faceUv * 16.0), 0)).a == 0.0)
        {
            discard;
        }

        float3 clampedColor = clamp(fragColor.rgb * (tile.rgb * 2.0), 0.0, 1.0);
        fragColor.rgb = lerp(fragColor.rgb, clampedColor, tile.a);

        // transparent faces use the texture's opacity
        if (fragColor.a < 254.5 / 255.0)
        {
            fragColor.a = tile.a;
        }
    }

    float viewDist = length(input.vertexWorldPos);

    if (fragUniform.uDitherDhRendering != 0)
    {
        float worldNoise = bayerMatrix4x4(input.position.xy);
        worldNoise += 0.001;

        float fadeStep = smoothstep(fragUniform.uClipDistance, fragUniform.uClipDistance * 1.5, viewDist);
        if (fadeStep <= worldNoise)
        {
            discard;
        }
    }
    else
    {
        if (viewDist < fragUniform.uClipDistance && fragUniform.uClipDistance > 0.0)
        {
            discard;
        }
    }

    if (fragUniform.uNoiseEnabled != 0
        && input.vTextureTileId == 0u)
    {
        applyNoise(fragColor, input.vPos, viewDist);
    }

    return fragColor;
}