#include "dh_gpu_decode.slangh"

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

// The normal index order is EDhDirection: 0 down, 1 up, 2 north, 3 south, 4 west, 5 east
float2 blockFaceUv(float3 pos, uint normalIndex)
{
    if (normalIndex == 0u) return float2(pos.x, 1.0 - pos.z); // down
    if (normalIndex == 1u) return float2(pos.x, pos.z); // up
    if (normalIndex == 2u) return float2(1.0 - pos.x, 1.0 - pos.y); // north
    if (normalIndex == 3u) return float2(pos.x, 1.0 - pos.y); // south
    if (normalIndex == 4u) return float2(pos.z, 1.0 - pos.y); // west
    return float2(1.0 - pos.z, 1.0 - pos.y); // east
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

    float noiseAmplification = root.fragUniform.uNoiseIntensity;
    float lum = (fragColor.r + fragColor.g + fragColor.b) / 3.0;
    float lumCentered = lum * 2.0 - 1.0;
    noiseAmplification = (1.0 - lumCentered * lumCentered) * noiseAmplification;
    noiseAmplification *= fragColor.a;

    float randomValue = rand(quantizeColor(fixedVPos, root.fragUniform.uNoiseSteps)) * 2.0 * noiseAmplification - noiseAmplification;

    float3 newCol = fragColor.rgb + (1.0 - fragColor.rgb) * randomValue;
    newCol = clamp(newCol, 0.0, 1.0);

    if (root.fragUniform.uNoiseDropoff != 0)
    {
        float distF = min(viewDist / float(root.fragUniform.uNoiseDropoff), 1.0);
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
    int x = int(st.x) & 3;
    int y = int(st.y) & 3;
    int index = y * 4 + x;
    return bayer4x4[index] / 16.0;
}

[shader("fragment")]
float4 fragMain(TerrainVarying input) : SV_Target
{
    float4 fragColor = input.vertexColor;
    uint textureTileId = (input.vPackedIds >> 3u) & 0xFFFFu;
    uint usesModelUv = (input.vPackedIds >> 19u) & 1u;
    DescriptorHandle<Texture2D<float4>> blockAtlas = (DescriptorHandle<Texture2D<float4>>)root.atlasImage;
    DescriptorHandle<SamplerState> blockAtlasSampler = (DescriptorHandle<SamplerState>)root.atlasSampler;

    if (textureTileId != 0u)
    {
        uint atlasWidth;
        uint atlasHeight;
        (*blockAtlas).GetDimensions(atlasWidth, atlasHeight);
        float2 atlasSize = float2(float(atlasWidth), float(atlasHeight));
        float2 tileOrigin = float2(float(textureTileId % 256u), float(textureTileId / 256u)) * 16.0;
        float2 faceUv = (usesModelUv != 0u) ? min(input.vPosOrUv.xy, float2(0.999, 0.999)) : input.vPosOrUv.xy;
        float2 tileScale = 16.0 / atlasSize;
        float2 uv = tileOrigin / atlasSize + frac(faceUv) * tileScale;
        float4 tile = (*blockAtlas).SampleGrad((*blockAtlasSampler), uv, ddx(faceUv) * tileScale, ddy(faceUv) * tileScale);

        // clear pixels in model textures are cut out
        if (usesModelUv != 0u
            && (*blockAtlas).Load(int3(int2(tileOrigin + faceUv * 16.0), 0)).a == 0.0)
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

    float viewDist = input.vViewDist;

    if (root.fragUniform.uDitherDhRendering != 0)
    {
        float worldNoise = bayerMatrix4x4(input.position.xy);
        worldNoise += 0.001;

        float fadeStep = smoothstep(root.fragUniform.uClipDistance, root.fragUniform.uClipDistance * 1.5, viewDist);
        if (fadeStep <= worldNoise)
        {
            discard;
        }
    }
    else
    {
        if (viewDist < root.fragUniform.uClipDistance && root.fragUniform.uClipDistance > 0.0)
        {
            discard;
        }
    }

    if (root.fragUniform.uNoiseEnabled != 0
        && textureTileId == 0u)
    {
        applyNoise(fragColor, input.vPosOrUv, viewDist);
    }

    return fragColor;
}
